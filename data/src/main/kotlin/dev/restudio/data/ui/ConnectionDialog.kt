package dev.restudio.data.ui

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.platform.ide.progress.runWithModalProgressBlocking
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.selected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.layout.ComponentPredicate
import dev.restudio.data.DataBundle
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnector
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.TlsMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.swing.JComboBox
import javax.swing.JComponent

/** Adds or edits a connection. [config] gets the values when the user clicks OK. */
class ConnectionDialog(
  private val project: Project,
  private val config: ConnectionConfig,
  password: String?,
  sshSecret: String? = null,
) : DialogWrapper(project) {
  private val passwordField = JBPasswordField().apply { text = password.orEmpty() }
  private val sshSecretField = JBPasswordField().apply { text = sshSecret.orEmpty() }
  private val sshPortField = JBTextField(config.sshPort.toString(), 6)
  private lateinit var kindBox: JComboBox<DataKind>
  private val portField = JBTextField(config.port.takeIf { it > 0 }?.toString().orEmpty(), 6)
  private val portText: String get() = portField.text.trim()
  private val urlField = JBTextField()
  private lateinit var urlComment: javax.swing.JEditorPane

  /** The password that the user typed. */
  val password: String get() = String(passwordField.password)

  /** The SSH password or key passphrase that the user typed. */
  val sshSecret: String get() = String(sshSecretField.password)

  private val content = panel {
    row(DataBundle.message("dialog.name")) { textField().bindText(config::name).align(AlignX.FILL).focused() }
    row(DataBundle.message("dialog.kind")) {
      kindBox = comboBox(DataKind.entries).bindItem({ config.kind }, { config.kind = it ?: DataKind.POSTGRESQL }).component
    }
    val usesFile = object : ComponentPredicate() {
      override fun invoke() = (kindBox.selectedItem as DataKind).usesFile
      override fun addListener(listener: (Boolean) -> Unit) {
        kindBox.addItemListener { listener(invoke()) }
      }
    }
    val server = object : ComponentPredicate() {
      override fun invoke() = !usesFile()
      override fun addListener(listener: (Boolean) -> Unit) = usesFile.addListener { listener(!it) }
    }
    val multiHost = object : ComponentPredicate() {
      override fun invoke() = (kindBox.selectedItem as DataKind).multiHost
      override fun addListener(listener: (Boolean) -> Unit) {
        kindBox.addItemListener { listener(invoke()) }
      }
    }
    val hasUrl = object : ComponentPredicate() {
      override fun invoke() = (kindBox.selectedItem as DataKind).urlSchemes.isNotEmpty()
      override fun addListener(listener: (Boolean) -> Unit) {
        kindBox.addItemListener { listener(invoke()) }
      }
    }
    val noUrl = object : ComponentPredicate() {
      override fun invoke() = urlField.text.isBlank() || !hasUrl()
      override fun addListener(listener: (Boolean) -> Unit) {
        urlField.document.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
          override fun textChanged(e: javax.swing.event.DocumentEvent) = listener(invoke())
        })
        hasUrl.addListener { listener(invoke()) }
      }
    }
    row(DataBundle.message("dialog.url")) {
      cell(urlField).bindText(config::url).align(AlignX.FILL)
      urlComment = comment("").component
    }.visibleIf(hasUrl)
    row(DataBundle.message("dialog.host")) {
      textField().bindText(config::host).align(AlignX.FILL)
      label(DataBundle.message("dialog.port"))
      cell(portField)
    }.visibleIf(server).enabledIf(noUrl)
    row("") { comment(DataBundle.message("dialog.host.list.comment")) }.visibleIf(multiHost)
    row(DataBundle.message("dialog.database")) { textField().bindText(config::database).align(AlignX.FILL) }.visibleIf(server).enabledIf(noUrl)
    row(DataBundle.message("dialog.user")) { textField().bindText(config::user).align(AlignX.FILL) }.visibleIf(server)
    row(DataBundle.message("dialog.password")) { cell(passwordField).align(AlignX.FILL) }.visibleIf(server)
    row(DataBundle.message("dialog.tls")) {
      comboBox(TlsMode.entries, com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: TlsMode -> DataBundle.message("dialog.tls." + it.name.lowercase()) })
        .bindItem({ config.tlsMode }, { config.tlsMode = it ?: TlsMode.DISABLE })
    }.visibleIf(server)
    row(DataBundle.message("dialog.tls.ca")) {
      textFieldWithBrowseButton(FileChooserDescriptorFactory.singleFile().withTitle(DataBundle.message("dialog.tls.ca.title")), project)
        .bindText(config::tlsCaFile).align(AlignX.FILL)
        .comment(DataBundle.message("dialog.tls.ca.comment"))
    }.visibleIf(server)
    row(DataBundle.message("dialog.file")) {
      textFieldWithBrowseButton(FileChooserDescriptorFactory.singleFile().withTitle(DataBundle.message("dialog.file.title")), project)
        .bindText(config::file).align(AlignX.FILL)
    }.visibleIf(usesFile)
    collapsibleGroup(DataBundle.message("dialog.ssh")) {
      lateinit var useSsh: com.intellij.ui.dsl.builder.Cell<javax.swing.JCheckBox>
      row { useSsh = checkBox(DataBundle.message("dialog.ssh.use")).bindSelected(config::sshEnabled) }
      val enabled = useSsh.selected
      row(DataBundle.message("dialog.host")) {
        textField().bindText(config::sshHost).align(AlignX.FILL)
        label(DataBundle.message("dialog.port"))
        cell(sshPortField)
      }.enabledIf(enabled)
      row(DataBundle.message("dialog.user")) { textField().bindText(config::sshUser).align(AlignX.FILL) }.enabledIf(enabled)
      row(DataBundle.message("dialog.ssh.key")) {
        textFieldWithBrowseButton(FileChooserDescriptorFactory.singleFile().withTitle(DataBundle.message("dialog.ssh.key.title")), project)
          .bindText(config::sshKeyFile).align(AlignX.FILL)
          .comment(DataBundle.message("dialog.ssh.key.comment"))
      }.enabledIf(enabled)
      row(DataBundle.message("dialog.ssh.secret")) { cell(sshSecretField).align(AlignX.FILL) }.enabledIf(enabled)
      row(DataBundle.message("dialog.ssh.jump")) {
        textField().bindText(config::sshJump).align(AlignX.FILL).comment(DataBundle.message("dialog.ssh.jump.comment"))
      }.enabledIf(enabled)
    }.apply { expanded = config.sshEnabled }.visibleIf(server)
    row {
      button(DataBundle.message("dialog.test")) { testConnection() }
    }
  }

  init {
    title = DataBundle.message(if (config.id.isEmpty()) "dialog.title.add" else "dialog.title.edit")
    updateUrlComment()
    // A new connection gets the default port of the kind that the user selects.
    kindBox.addItemListener {
      val kind = kindBox.selectedItem as DataKind
      updateUrlComment()
      if (DataKind.entries.any { it.defaultPort.toString() == portText } || portText.isEmpty()) {
        portField.text = kind.defaultPort.toString()
      }
    }
    init()
  }

  override fun createCenterPanel(): JComponent = content

  private fun updateUrlComment() {
    val examples = when (kindBox.selectedItem as DataKind) {
      DataKind.POSTGRESQL -> "jdbc:postgresql://host1:5432,host2:5432/db?targetServerType=primary"
      DataKind.MYSQL -> "jdbc:mysql://host:3306/db"
      DataKind.ORACLE -> "jdbc:oracle:thin:@(DESCRIPTION=...)"
      DataKind.SQLSERVER -> "jdbc:sqlserver://host:1433;databaseName=db;multiSubnetFailover=true"
      DataKind.REDIS -> "redis://host:6379/0, rediss://..., redis-sentinel://host:26379#master"
      DataKind.MONGODB -> "mongodb://host1,host2/?replicaSet=rs0, mongodb+srv://cluster.example.com"
      else -> ""
    }
    urlComment.text = DataBundle.message("dialog.url.comment", examples)
  }

  override fun doValidate(): ValidationInfo? {
    content.apply()
    if (config.name.isBlank()) return ValidationInfo(DataBundle.message("dialog.error.name"))
    if (config.usesUrl && config.kind.urlSchemes.none { config.url.trim().startsWith(it) }) {
      return ValidationInfo(DataBundle.message("dialog.error.url", config.kind.urlSchemes.joinToString()), urlField)
    }
    if (config.usesSsh && (config.usesUrl || config.endpoints().size > 1)) return ValidationInfo(DataBundle.message("ssh.error.cluster"))
    if (!config.kind.usesFile && portText.toIntOrNull() !in 1..65535) return ValidationInfo(DataBundle.message("dialog.error.port"))
    if (config.kind.usesFile && config.file.isBlank()) return ValidationInfo(DataBundle.message("dialog.error.file"))
    if (config.usesSsh && sshPortField.text.trim().toIntOrNull() !in 1..65535) return ValidationInfo(DataBundle.message("dialog.error.port"))
    if (config.sshEnabled && config.sshHost.isBlank() && !config.kind.usesFile) return ValidationInfo(DataBundle.message("dialog.error.ssh.host"))
    return null
  }

  override fun doOKAction() {
    content.apply()
    config.port = portText.toIntOrNull() ?: config.kind.defaultPort
    config.sshPort = sshPortField.text.trim().toIntOrNull() ?: 22
    super.doOKAction()
  }

  private fun testConnection() {
    content.apply()
    val probe = config.copy().also {
      it.port = portText.toIntOrNull() ?: it.kind.defaultPort
      it.sshPort = sshPortField.text.trim().toIntOrNull() ?: 22
    }
    val typed = password
    val typedSsh = sshSecret.ifEmpty { null }
    val error = runWithModalProgressBlocking(project, DataBundle.message("dialog.test.progress")) {
      withContext(Dispatchers.IO) {
        runCatching { DataConnector.connect(probe, typed, typedSsh).close() }.exceptionOrNull()
      }
    }
    if (error == null) Messages.showInfoMessage(content, DataBundle.message("dialog.test.ok"), DataBundle.message("dialog.test.title"))
    else Messages.showErrorDialog(content, error.message ?: error.javaClass.simpleName, DataBundle.message("dialog.test.title"))
  }
}
