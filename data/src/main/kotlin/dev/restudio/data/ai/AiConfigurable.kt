package dev.restudio.data.ai

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.rows
import com.intellij.ui.dsl.builder.selected
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.layout.selectedValueMatches
import com.intellij.util.ui.JBFont
import dev.restudio.data.DataBundle
import dev.restudio.data.ai.mcp.McpServer
import dev.restudio.data.ai.mcp.McpService
import java.awt.datatransfer.StringSelection
import javax.swing.JLabel

/** The settings page Settings | ReStudio | Data AI. */
class AiConfigurable : BoundConfigurable(DataBundle.message("ai.settings.title")) {
  private val keyField = JBPasswordField()

  /** The API key in the password safe, after the background read. Null until the read ends. */
  private var savedKey: String? = null
  private val mcpStatus = JLabel()
  private val mcpConfig = JBTextArea(10, 36).apply {
    isEditable = false
    // The line with the token is long. Without the wrap, it makes the page wider than the window.
    lineWrap = true
    font = JBFont.create(java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, font.size))
  }
  private var mcpToken: String? = null

  override fun createPanel(): DialogPanel {
    loadSecrets()
    return panel {
      lateinit var provider: com.intellij.ui.dsl.builder.Cell<com.intellij.openapi.ui.ComboBox<AiProvider>>
      row(DataBundle.message("ai.settings.provider")) {
        provider = comboBox(AiProvider.entries, textListCellRenderer("") { it: AiProvider -> DataBundle.message("ai.provider." + it.name.lowercase()) })
          .bindItem({ AiSettings.provider }, { AiSettings.provider = it ?: AiProvider.OFF })
          .comment(DataBundle.message("ai.settings.provider.comment"), COMMENT_WIDTH)
      }
      val service = provider.component.selectedValueMatches { it?.isCommand != true }
      row(DataBundle.message("ai.settings.command")) {
        textField().bindText(AiSettings::command).align(AlignX.FILL).comment(DataBundle.message("ai.settings.command.comment"), COMMENT_WIDTH)
      }.visibleIf(provider.component.selectedValueMatches { it?.isCommand == true })
      lateinit var baseUrl: javax.swing.JTextField
      row(DataBundle.message("ai.settings.base.url")) {
        baseUrl = textField().bindText(AiSettings::baseUrl).align(AlignX.FILL).comment(DataBundle.message("ai.settings.base.url.comment"), COMMENT_WIDTH).component
      }.visibleIf(service)
      row(DataBundle.message("ai.settings.model")) {
        val model = textField().bindText(AiSettings::model).columns(30).comment(DataBundle.message("ai.settings.model.comment", AiProvider.ANTHROPIC.defaultModel), COMMENT_WIDTH).component
        button(DataBundle.message("ai.settings.models.load")) { event ->
          loadModels(event.source as javax.swing.JComponent, provider.component.item ?: AiProvider.OFF, baseUrl.text, model)
        }.visibleIf(service)
      }.visibleIf(provider.component.selectedValueMatches { it != AiProvider.COMMAND })
      row(DataBundle.message("ai.settings.prices")) {
        textField().bindText(AiSettings::priceInput).columns(7).applyToComponent {
          emptyText.text = DataBundle.message("ai.settings.prices.input")
          getAccessibleContext().accessibleName = DataBundle.message("ai.settings.prices.input")
        }
        textField().bindText(AiSettings::priceCachedInput).columns(7).applyToComponent {
          emptyText.text = DataBundle.message("ai.settings.prices.cached")
          getAccessibleContext().accessibleName = DataBundle.message("ai.settings.prices.cached")
        }
        textField().bindText(AiSettings::priceCacheWrite).columns(7).applyToComponent {
          emptyText.text = DataBundle.message("ai.settings.prices.cache.write")
          getAccessibleContext().accessibleName = DataBundle.message("ai.settings.prices.cache.write")
        }
        textField().bindText(AiSettings::priceOutput).columns(7).applyToComponent {
          emptyText.text = DataBundle.message("ai.settings.prices.output")
          getAccessibleContext().accessibleName = DataBundle.message("ai.settings.prices.output")
        }.comment(DataBundle.message("ai.settings.prices.comment"), COMMENT_WIDTH)
      }.visibleIf(service)
      row(DataBundle.message("ai.settings.key")) {
        cell(keyField).align(AlignX.FILL).comment(DataBundle.message("ai.settings.key.comment"), COMMENT_WIDTH)
      }.visibleIf(service)
      row(DataBundle.message("ai.settings.max.tokens")) {
        intTextField(256..128_000).bindIntText(AiSettings::maxTokens).columns(8)
      }.visibleIf(service)
      group(DataBundle.message("ai.settings.agent")) {
        row { comment(DataBundle.message("ai.settings.agent.comment"), COMMENT_WIDTH) }
        row(DataBundle.message("ai.settings.agent.context")) {
          intTextField(2_048..2_000_000).bindIntText(AiSettings::agentContextTokens).columns(8)
            .comment(DataBundle.message("ai.settings.agent.context.comment"), COMMENT_WIDTH)
        }
        row(DataBundle.message("ai.settings.agent.reasoning")) {
          textField().bindText(AiSettings::agentReasoningEffort).columns(8)
            .comment(DataBundle.message("ai.settings.agent.reasoning.comment"), COMMENT_WIDTH)
        }.visibleIf(provider.component.selectedValueMatches { it == AiProvider.OPENAI_COMPATIBLE })
        row(DataBundle.message("ai.settings.agent.penalty")) {
          textField().bindText(AiSettings::agentFrequencyPenalty).columns(6).applyToComponent {
            emptyText.text = DataBundle.message("ai.settings.agent.penalty.frequency")
            getAccessibleContext().accessibleName = DataBundle.message("ai.settings.agent.penalty.frequency")
          }
          textField().bindText(AiSettings::agentPresencePenalty).columns(6).applyToComponent {
            emptyText.text = DataBundle.message("ai.settings.agent.penalty.presence")
            getAccessibleContext().accessibleName = DataBundle.message("ai.settings.agent.penalty.presence")
          }.comment(DataBundle.message("ai.settings.agent.penalty.comment"), COMMENT_WIDTH)
        }.visibleIf(provider.component.selectedValueMatches { it == AiProvider.OPENAI_COMPATIBLE })
        row(DataBundle.message("ai.settings.agent.instructions")) {
          textArea().rows(4).bindText(AiSettings::agentInstructions).align(AlignX.FILL)
            .comment(DataBundle.message("ai.settings.agent.instructions.comment"), COMMENT_WIDTH)
        }
        row(DataBundle.message("ai.settings.agent.steps")) {
          intTextField(1..500).bindIntText(AiSettings::agentMaxSteps).columns(5)
        }
        row(DataBundle.message("ai.settings.agent.commands")) {
          textArea().rows(4).bindText(AiSettings::agentAllowedCommands).align(AlignX.FILL)
            .comment(DataBundle.message("ai.settings.agent.commands.comment"), COMMENT_WIDTH)
        }
        row(DataBundle.message("ai.settings.agent.ssh")) {
          textField().bindText(AiSettings::agentSshHost).columns(24).comment(DataBundle.message("ai.settings.agent.ssh.comment"), COMMENT_WIDTH)
        }
        row(DataBundle.message("ai.settings.agent.ssh.folder")) {
          textField().bindText(AiSettings::agentSshFolder).columns(24)
        }
        row(DataBundle.message("ai.settings.agent.search")) {
          val search = comboBox(dev.restudio.data.ai.agent.AgentSearchProvider.entries,
            com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: dev.restudio.data.ai.agent.AgentSearchProvider -> DataBundle.message("ai.settings.agent.search." + it.name.lowercase()) })
            .bindItem({ AiSettings.agentSearch }, { AiSettings.agentSearch = it ?: dev.restudio.data.ai.agent.AgentSearchProvider.DUCKDUCKGO })
          textField().bindText(AiSettings::agentSearxngUrl).columns(22)
            .applyToComponent { emptyText.text = "https://searx.example.org"; toolTipText = DataBundle.message("ai.settings.agent.search.searxng.url") }
            .visibleIf(search.component.selectedValueMatches { it == dev.restudio.data.ai.agent.AgentSearchProvider.SEARXNG })
        }
        row(DataBundle.message("ai.settings.agent.mcp")) {
          textArea().rows(6).bindText(AiSettings::agentMcpServers).align(AlignX.FILL)
            .applyToComponent { font = com.intellij.openapi.editor.colors.EditorColorsManager.getInstance().globalScheme.getFont(com.intellij.openapi.editor.colors.EditorFontType.PLAIN) }
            .comment(DataBundle.message("ai.settings.agent.mcp.comment"), COMMENT_WIDTH)
            .validationOnInput { area ->
              runCatching { dev.restudio.data.ai.agent.AgentMcpConfig.parse(area.text) { "" } }.exceptionOrNull()?.let { error(it.message ?: "") }
            }
        }
        row {
          checkBox(DataBundle.message("ai.settings.agent.data")).bindSelected(AiSettings::agentDataTools)
            .comment(DataBundle.message("ai.settings.agent.data.comment"), COMMENT_WIDTH)
        }
      }
      group(DataBundle.message("ai.settings.completion")) {
        lateinit var on: com.intellij.ui.dsl.builder.Cell<javax.swing.JCheckBox>
        row {
          on = checkBox(DataBundle.message("ai.settings.completion.enabled")).bindSelected(AiSettings::completionEnabled)
            .comment(DataBundle.message("ai.settings.completion.enabled.comment"), COMMENT_WIDTH)
        }
        row(DataBundle.message("ai.settings.completion.url")) {
          textField().bindText(AiSettings::completionBaseUrl).align(AlignX.FILL)
            .applyToComponent { emptyText.text = "http://localhost:8012" }
            .comment(DataBundle.message("ai.settings.completion.url.comment"), COMMENT_WIDTH)
        }.enabledIf(on.selected)
        row(DataBundle.message("ai.settings.completion.model")) {
          textField().bindText(AiSettings::completionModel).columns(30)
        }.enabledIf(on.selected)
        row(DataBundle.message("ai.settings.completion.delay")) {
          intTextField(0..5_000).bindIntText(AiSettings::completionDelay).columns(6)
        }.enabledIf(on.selected)
      }
      group(DataBundle.message("ai.settings.mcp")) {
        lateinit var enabled: com.intellij.ui.dsl.builder.Cell<javax.swing.JCheckBox>
        row {
          enabled = checkBox(DataBundle.message("ai.settings.mcp.enabled")).bindSelected(AiSettings::mcpEnabled)
            .comment(DataBundle.message("ai.settings.mcp.enabled.comment"), COMMENT_WIDTH)
        }
        row {
          checkBox(DataBundle.message("ai.settings.mcp.writes")).bindSelected(AiSettings::mcpAllowWrites)
            .comment(DataBundle.message("ai.settings.mcp.writes.comment"), COMMENT_WIDTH)
        }.enabledIf(enabled.selected)
        row {
          checkBox(DataBundle.message("ai.settings.mcp.kubernetes")).bindSelected(AiSettings::mcpKubernetes)
            .comment(DataBundle.message("ai.settings.mcp.kubernetes.comment"), COMMENT_WIDTH)
        }.enabledIf(enabled.selected)
        row { cell(mcpStatus) }
        row(DataBundle.message("ai.settings.mcp.config")) {
          cell(mcpConfig).align(AlignX.FILL)
        }
        row {
          button(DataBundle.message("ai.settings.mcp.copy")) {
            CopyPasteManager.getInstance().setContents(StringSelection(mcpConfig.text))
          }
          button(DataBundle.message("ai.settings.mcp.new.token")) { newToken() }
        }
      }
    }
  }

  override fun isModified(): Boolean = super.isModified() || savedKey != null && String(keyField.password) != savedKey

  override fun apply() {
    super.apply()
    val key = String(keyField.password)
    val keyChanged = savedKey != null && key != savedKey
    if (keyChanged) savedKey = key
    background {
      if (keyChanged) AiSecrets.apiKey = key
      val error = McpService.getInstance().sync()
      showMcp(error?.message)
    }
  }

  override fun reset() {
    super.reset()
    savedKey?.let { keyField.text = it }
  }

  private fun loadSecrets() {
    background {
      val key = AiSecrets.apiKey.orEmpty()
      mcpToken = AiSecrets.mcpToken
      ApplicationManager.getApplication().invokeLater({
        savedKey = key
        keyField.text = key
      }, ModalityState.any())
      showMcp(null)
    }
  }

  /**
   * Reads the model list of the service with the values on the page, also the unsaved ones, and shows it under [anchor].
   * The chosen name goes into [model].
   */
  private fun loadModels(anchor: javax.swing.JComponent, provider: AiProvider, baseUrl: String, model: javax.swing.JTextField) {
    val key = String(keyField.password).ifBlank { null }
    val url = baseUrl.trim().ifEmpty { provider.defaultBaseUrl }
    background {
      val result = runCatching { AiClient(AiEndpoint(provider, url, "", key, 1)).models() }
      ApplicationManager.getApplication().invokeLater({
        val names = result.getOrNull()
        when {
          names == null -> com.intellij.openapi.ui.Messages.showErrorDialog(anchor, result.exceptionOrNull()?.message.orEmpty(), DataBundle.message("ai.settings.models.failed"))
          names.isEmpty() -> com.intellij.openapi.ui.Messages.showInfoMessage(anchor, DataBundle.message("ai.settings.models.empty"), DataBundle.message("ai.settings.models.load"))
          else -> com.intellij.openapi.ui.popup.JBPopupFactory.getInstance().createPopupChooserBuilder(names)
            .setTitle(DataBundle.message("ai.settings.models.title"))
            .setNamerForFiltering { it }
            .setItemChosenCallback { model.text = it }
            .createPopup().showUnderneathOf(anchor)
        }
      }, ModalityState.stateForComponent(anchor))
    }
  }

  private fun newToken() {
    background {
      mcpToken = AiSecrets.newMcpToken()
      val error = McpService.getInstance().sync(restart = true)
      showMcp(error?.message)
    }
  }

  /** Shows the state of the MCP server and the client configuration. Call it on a background thread. */
  private fun showMcp(error: String?) {
    val token = mcpToken ?: AiSecrets.mcpToken.also { mcpToken = it }
    val url = McpService.getInstance().url
    val port = AiSettings.mcpPort
    val status = when {
      error != null -> DataBundle.message("ai.settings.mcp.failed", error)
      url != null -> DataBundle.message("ai.settings.mcp.running", url)
      else -> DataBundle.message("ai.settings.mcp.stopped")
    }
    val configText = McpServer.clientConfig(url ?: "http://127.0.0.1:${if (port > 0) port else "<port>"}${McpServer.PATH}", token)
    ApplicationManager.getApplication().invokeLater({
      mcpStatus.text = status
      mcpConfig.text = configText
    }, ModalityState.any())
  }

  private fun background(block: () -> Unit) {
    ApplicationManager.getApplication().executeOnPooledThread(block)
  }

  private companion object {
    /** The longest comment line. With the default of 70 characters, the page is wider than the Settings window. */
    const val COMMENT_WIDTH = 55
  }
}
