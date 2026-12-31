package dev.restudio.data.ui

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.platform.ide.progress.runWithModalProgressBlocking
import com.intellij.ui.ScreenUtil
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.selected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.layout.ComponentPredicate
import com.intellij.ui.layout.and
import com.intellij.ui.layout.not
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.ConnectionType
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataConnector
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.MongoDriver
import dev.restudio.data.model.TlsMode
import dev.restudio.data.net.LoginSource
import dev.restudio.data.net.NetworkRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.event.ActionEvent
import javax.swing.Action
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities

/** Adds or edits a connection. [config] gets the values when the user clicks OK. */
class ConnectionDialog(
  private val project: Project,
  private val config: ConnectionConfig,
  password: String?,
  sshSecret: String? = null,
  proxyPassword: String? = null,
) : DialogWrapper(project) {
  private val databaseLabel = javax.swing.JLabel()
  private val passwordLabel = javax.swing.JLabel()
  private val passwordField = JBPasswordField().apply { text = password.orEmpty().takeIf { config.kind != DataKind.KUBERNETES }.orEmpty() }
  /** The pasted kubeconfig of a Kubernetes connection. It goes into the password safe, as a password does. */
  private val kubeconfigArea = com.intellij.ui.components.JBTextArea(password.orEmpty().takeIf { config.kind == DataKind.KUBERNETES }.orEmpty(), 8, 60).apply {
    font = com.intellij.openapi.editor.colors.EditorColorsManager.getInstance().globalScheme.getFont(com.intellij.openapi.editor.colors.EditorFontType.PLAIN)
    emptyText.text = DataBundle.message("dialog.k8s.paste.empty")
    getAccessibleContext().accessibleName = DataBundle.message("dialog.k8s.paste")
  }
  private val sshSecretField = JBPasswordField().apply { text = sshSecret.orEmpty() }
  private val proxyPasswordField = JBPasswordField().apply { text = proxyPassword.orEmpty() }
  private lateinit var loginBox: JComboBox<LoginSource>
  private lateinit var routeBox: JComboBox<NetworkRoute>
  private lateinit var networkBox: JComboBox<String>
  private val sshPortField = JBTextField(config.sshPort.toString(), 6)
  private lateinit var kindBox: JComboBox<DataKind>
  /** The Kubernetes fields: a field, its getter and setter, and whether it writes now. Two rows share each setting. */
  private val kubeFields = mutableListOf<Pair<Triple<JBTextField, () -> String, (String) -> Unit>, () -> Boolean>>()
  private val portField = JBTextField(config.port.takeIf { it > 0 }?.toString().orEmpty(), 6)
  private val portText: String get() = portField.text.trim()
  private val urlField = JBTextField()
  private lateinit var urlComment: javax.swing.JEditorPane
  private lateinit var typeBox: JComboBox<ConnectionType>
  private lateinit var customColor: javax.swing.JCheckBox
  private val colorPanel = com.intellij.ui.ColorPanel()
  private lateinit var groupBox: JComboBox<String>
  private lateinit var confirmBox: javax.swing.JCheckBox
  private lateinit var readOnlyBox: javax.swing.JCheckBox
  private val nameField = JBTextField()
  private val hostField = JBTextField()

  /** True when the user chose the connection type. Until then, the dialog guesses it from the name and the host. */
  private var typeChosen = config.connectionType != ConnectionType.NONE || config.name.isNotBlank()
  private var guessing = false

  /** The password that the user typed. */
  val password: String get() = if (kindBox.selectedItem == DataKind.KUBERNETES) kubeconfigArea.text.trim() else String(passwordField.password)

  /** The SSH password or key passphrase that the user typed. */
  val sshSecret: String get() = String(sshSecretField.password)

  val proxyPassword: String get() = String(proxyPasswordField.password)

  /** True while [test] is true for the selection of [box]. */
  private fun <T> whenSelected(box: JComboBox<T>, test: (T?) -> Boolean) = object : ComponentPredicate() {
    @Suppress("UNCHECKED_CAST")
    override fun invoke() = test(box.selectedItem as T?)
    override fun addListener(listener: (Boolean) -> Unit) = box.addItemListener { listener(invoke()) }
  }

  private val content = panel {
    row(DataBundle.message("dialog.name")) { cell(nameField).bindText(config::name).align(AlignX.FILL).focused() }
    row(DataBundle.message("dialog.kind")) {
      kindBox = comboBox(DataKind.entries).bindItem({ config.kind }, { config.kind = it ?: DataKind.POSTGRESQL }).component
    }
    val usesFile = object : ComponentPredicate() {
      override fun invoke() = (kindBox.selectedItem as DataKind).usesFile
      override fun addListener(listener: (Boolean) -> Unit) {
        kindBox.addItemListener { listener(invoke()) }
      }
    }
    // A Kubernetes connection has no host or login of its own: kubectl reads them from the kubeconfig.
    val kube = object : ComponentPredicate() {
      override fun invoke() = kindBox.selectedItem == DataKind.KUBERNETES
      override fun addListener(listener: (Boolean) -> Unit) {
        kindBox.addItemListener { listener(invoke()) }
      }
    }
    val server = object : ComponentPredicate() {
      override fun invoke() = !usesFile() && !kube()
      override fun addListener(listener: (Boolean) -> Unit) {
        usesFile.addListener { listener(invoke()) }
        kube.addListener { listener(invoke()) }
      }
    }
    fun kubeText(get: () -> String, set: (String) -> Unit, active: () -> Boolean) = JBTextField(get()).also { field ->
      kubeFields += Triple(field, get, set) to active
    }
    val kubeContextField = kubeText({ config.kubeContext }, { config.kubeContext = it }) { kindBox.selectedItem == DataKind.KUBERNETES }
    val kubeNamespaceField = kubeText({ config.kubeNamespace }, { config.kubeNamespace = it }) { kindBox.selectedItem == DataKind.KUBERNETES }
    row(DataBundle.message("dialog.kube.context")) {
      cell(kubeContextField).align(AlignX.FILL).comment(DataBundle.message("dialog.k8s.context.comment"))
    }.visibleIf(kube)
    row(DataBundle.message("dialog.kube.namespace")) {
      cell(kubeNamespaceField).align(AlignX.FILL).comment(DataBundle.message("dialog.k8s.namespace.comment"))
    }.visibleIf(kube)
    row(DataBundle.message("dialog.kube.config")) {
      val chooser = textFieldWithBrowseButton(FileChooserDescriptorFactory.singleFile().withTitle(DataBundle.message("dialog.kube.config.title")), project)
        .align(AlignX.FILL).comment(DataBundle.message("dialog.kube.config.comment")).component
      chooser.text = config.kubeConfig
      kubeFields += Triple(chooser.textField as JBTextField? ?: JBTextField(), { config.kubeConfig }, { value: String -> config.kubeConfig = value }) to { kindBox.selectedItem == DataKind.KUBERNETES }
    }.visibleIf(kube)
    row(DataBundle.message("dialog.k8s.paste")) {
      cell(com.intellij.ui.components.JBScrollPane(kubeconfigArea)).align(AlignX.FILL).comment(DataBundle.message("dialog.k8s.paste.comment"))
    }.visibleIf(kube)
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
      // The comment goes below the field. Next to the field, the long text takes the width of the field.
      urlComment = cell(urlField).bindText(config::url).align(AlignX.FILL).comment(" ").comment!!
    }.visibleIf(hasUrl)
    row(DataBundle.message("dialog.host")) {
      // The host takes the free width, as in DataGrip. Without a resizable column, the grid gives it only its smallest width.
      cell(hostField).bindText(config::host).align(AlignX.FILL).resizableColumn()
      label(DataBundle.message("dialog.port"))
      cell(portField)
    }.visibleIf(server).enabledIf(noUrl)
    row("") { comment(DataBundle.message("dialog.host.list.comment")) }.visibleIf(multiHost)
    val consul = object : ComponentPredicate() {
      override fun invoke() = kindBox.selectedItem == DataKind.CONSUL
      override fun addListener(listener: (Boolean) -> Unit) {
        kindBox.addItemListener { listener(invoke()) }
      }
    }
    row("") { comment(DataBundle.message("dialog.consul.comment")) }.visibleIf(consul)
    fun kindIs(vararg kinds: DataKind) = object : ComponentPredicate() {
      override fun invoke() = kindBox.selectedItem in kinds
      override fun addListener(listener: (Boolean) -> Unit) {
        kindBox.addItemListener { listener(invoke()) }
      }
    }
    // Graylog and Grafana have no database or space.
    row(databaseLabel) { textField().bindText(config::database).align(AlignX.FILL) }.visibleIf(server and kindIs(DataKind.GRAYLOG, DataKind.GRAFANA).not()).enabledIf(noUrl)
    row("") { comment(DataBundle.message("dialog.kibana.space.comment")) }.visibleIf(kindIs(DataKind.KIBANA))
    row(DataBundle.message("dialog.user")) { textField().bindText(config::user).align(AlignX.FILL) }.visibleIf(server)
    row("") { comment(DataBundle.message("dialog.elastic.key.comment")) }.visibleIf(server and kindIs(DataKind.ELASTICSEARCH, DataKind.KIBANA))
    row("") { comment(DataBundle.message("dialog.graylog.token.comment")) }.visibleIf(server and kindIs(DataKind.GRAYLOG))
    row("") { comment(DataBundle.message("dialog.grafana.token.comment")) }.visibleIf(server and kindIs(DataKind.GRAFANA))
    row(DataBundle.message("dialog.login")) {
      // The list has the sources that fit the type. Another type can remove the selected one.
      fun sources(kind: DataKind) = LoginSource.entries.filter { it.fits(kind) || it == LoginSource.PASSWORD }
      loginBox = comboBox(sources(config.kind), com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: LoginSource -> DataBundle.message("dialog.login." + it.key) })
        .bindItem({ config.login }, { config.login = it ?: LoginSource.PASSWORD }).component
      kindBox.addItemListener {
        val before = loginBox.selectedItem
        val sources = sources(kindBox.selectedItem as DataKind)
        loginBox.model = com.intellij.ui.CollectionComboBoxModel(sources, before.takeIf { it in sources } as LoginSource? ?: LoginSource.PASSWORD)
        // A new model tells no item listener about its selection.
        loginBox.itemListeners.forEach { listener -> listener.itemStateChanged(java.awt.event.ItemEvent(loginBox, java.awt.event.ItemEvent.ITEM_STATE_CHANGED, loginBox.selectedItem, java.awt.event.ItemEvent.SELECTED)) }
      }
    }.visibleIf(server)
    row(passwordLabel) { cell(passwordField).align(AlignX.FILL) }.visibleIf(server and whenSelected(loginBox) { it == LoginSource.PASSWORD })
    for (source in LoginSource.entries.filter { it != LoginSource.PASSWORD }) {
      val selected = server and whenSelected(loginBox) { it == source }
      if (source.needsReference) row(DataBundle.message("dialog.login.reference." + source.key)) {
        // Each source has its own row, so the comment fits. The selected row gives the value.
        val field = JBTextField(config.loginReference)
        cell(field).align(AlignX.FILL)
          .onApply { if (loginBox.selectedItem == source) config.loginReference = field.text }
          .onIsModified { loginBox.selectedItem == source && field.text != config.loginReference }
          .comment(DataBundle.message("dialog.login.comment." + source.key))
      }.visibleIf(selected)
      else row("") { comment(DataBundle.message("dialog.login.comment." + source.key)) }.visibleIf(selected)
    }
    row(DataBundle.message("dialog.login.field")) {
      textField().bindText(config::loginField).columns(16).comment(DataBundle.message("dialog.login.field.comment"))
    }.visibleIf(server and whenSelected(loginBox) { it?.needsReference == true })
    val mongo = object : ComponentPredicate() {
      override fun invoke() = kindBox.selectedItem == DataKind.MONGODB
      override fun addListener(listener: (Boolean) -> Unit) {
        kindBox.addItemListener { listener(invoke()) }
      }
    }
    row(DataBundle.message("dialog.mongo.driver")) {
      comboBox(MongoDriver.entries, com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: MongoDriver -> DataBundle.message("dialog.mongo.driver." + it.name.lowercase()) })
        .bindItem({ config.mongoDriver }, { config.mongoDriver = it ?: MongoDriver.AUTO })
        .comment(DataBundle.message("dialog.mongo.driver.comment"))
    }.visibleIf(mongo)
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
    val others = DataConnections.getInstance().all.filter { it.id != config.id && it.networkOf.isEmpty() && (it.sshEnabled || it.route != NetworkRoute.DIRECT || it.id == config.networkOf) }
    if (others.isNotEmpty()) row(DataBundle.message("dialog.network.of")) {
      val names = others.associate { it.id to it.name }
      networkBox = comboBox(listOf("") + others.map { it.id }, com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: String -> names[it] ?: DataBundle.message("dialog.network.own") })
        .bindItem({ config.networkOf }, { config.networkOf = it.orEmpty() })
        .comment(DataBundle.message("dialog.network.of.comment")).component
    }.visibleIf(server)
    else networkBox = JComboBox(arrayOf(""))
    val ownNetwork = server and whenSelected(networkBox) { it.isNullOrEmpty() }
    collapsibleGroup(DataBundle.message("dialog.network")) {
      row(DataBundle.message("dialog.route")) {
        routeBox = comboBox(NetworkRoute.entries, com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: NetworkRoute -> DataBundle.message("dialog.route." + it.key) })
          .bindItem({ config.route }, { config.route = it ?: NetworkRoute.DIRECT }).component
        routeBox.addItemListener { SwingUtilities.invokeLater(::fitHeight) }
      }
      val proxy = whenSelected(routeBox) { it?.isProxy == true }
      row(DataBundle.message("dialog.host")) {
        textField().bindText(config::proxyHost).align(AlignX.FILL)
        label(DataBundle.message("dialog.port"))
        intTextField(1..65535).bindIntText(config::proxyPort).columns(6)
      }.visibleIf(proxy)
      row(DataBundle.message("dialog.user")) { textField().bindText(config::proxyUser).align(AlignX.FILL).comment(DataBundle.message("dialog.proxy.user.comment")) }.visibleIf(proxy)
      row(DataBundle.message("dialog.password")) { cell(proxyPasswordField).align(AlignX.FILL) }.visibleIf(proxy)
      val kubernetes = whenSelected(routeBox) { it == NetworkRoute.KUBERNETES }
      row(DataBundle.message("dialog.kube.resource")) { textField().bindText(config::kubeResource).align(AlignX.FILL).comment(DataBundle.message("dialog.kube.comment")) }.visibleIf(kubernetes)
      // These fields share the settings of a Kubernetes connection, so each one writes only while its route is selected.
      val routeKube = { routeBox.selectedItem == NetworkRoute.KUBERNETES && kindBox.selectedItem != DataKind.KUBERNETES }
      row(DataBundle.message("dialog.kube.namespace")) { cell(kubeText({ config.kubeNamespace }, { config.kubeNamespace = it }, routeKube)).align(AlignX.FILL) }.visibleIf(kubernetes)
      row(DataBundle.message("dialog.kube.context")) {
        cell(kubeText({ config.kubeContext }, { config.kubeContext = it }, routeKube)).align(AlignX.FILL).comment(DataBundle.message("dialog.kube.context.comment"))
      }.visibleIf(kubernetes)
      row(DataBundle.message("dialog.kube.config")) {
        val chooser = textFieldWithBrowseButton(FileChooserDescriptorFactory.singleFile().withTitle(DataBundle.message("dialog.kube.config.title")), project)
          .align(AlignX.FILL).comment(DataBundle.message("dialog.kube.config.comment")).component
        chooser.text = config.kubeConfig
        kubeFields += Triple(chooser.textField as JBTextField? ?: JBTextField(), { config.kubeConfig }, { value: String -> config.kubeConfig = value }) to routeKube
      }.visibleIf(kubernetes)
      row(DataBundle.message("dialog.ssm.target")) { textField().bindText(config::awsTarget).align(AlignX.FILL).comment(DataBundle.message("dialog.ssm.comment")) }
        .visibleIf(whenSelected(routeBox) { it == NetworkRoute.AWS_SSM })
    }.apply {
      expanded = config.route != NetworkRoute.DIRECT
      addExpandedListener { SwingUtilities.invokeLater(::fitHeight) }
    }.visibleIf(ownNetwork)
    val aws = object : ComponentPredicate() {
      override fun invoke() = server() && ((loginBox.selectedItem as LoginSource?)?.isAws == true || ownNetwork() && routeBox.selectedItem == NetworkRoute.AWS_SSM)
      override fun addListener(listener: (Boolean) -> Unit) {
        for (box in listOf(kindBox, loginBox, routeBox, networkBox)) box.addItemListener { listener(invoke()) }
      }
    }
    row(DataBundle.message("dialog.aws.profile")) {
      textField().bindText(config::awsProfile).columns(14)
      label(DataBundle.message("dialog.aws.region"))
      textField().bindText(config::awsRegion).columns(12)
    }.visibleIf(aws)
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
    }.apply {
      expanded = config.sshEnabled
      addExpandedListener { SwingUtilities.invokeLater(::fitHeight) }
    }.visibleIf(ownNetwork)
    // The section is closed when the connection uses the defaults, so the form is shorter.
    collapsibleGroup(DataBundle.message("dialog.environment")) {
      row(DataBundle.message("dialog.connection.type")) {
        typeBox = comboBox(ConnectionType.entries, com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: ConnectionType -> ConnectionDecor.typeName(it) })
          .bindItem({ config.connectionType }, { config.connectionType = it ?: ConnectionType.NONE }).component
      }
      row(DataBundle.message("dialog.color")) {
        customColor = checkBox(DataBundle.message("dialog.color.custom")).component
        cell(colorPanel)
      }.rowComment(DataBundle.message("dialog.color.comment"))
      row(DataBundle.message("dialog.group")) {
        val groups = (DataConnections.getInstance().all.map { it.group.trim() } + config.group).filter { it.isNotEmpty() }.distinct().sorted()
        groupBox = comboBox(listOf("") + groups).applyToComponent {
          isEditable = true
          selectedItem = config.group
        }.align(AlignX.FILL).comment(DataBundle.message("dialog.group.comment")).component
      }
      row { confirmBox = checkBox(DataBundle.message("dialog.confirm.writes")).bindSelected(config::confirmWrites).component }
      row { readOnlyBox = checkBox(DataBundle.message("dialog.read.only")).bindSelected(config::readOnly).component }
      row { checkBox(DataBundle.message("dialog.ai.read.only")).bindSelected(config::aiReadOnly) }
        .rowComment(DataBundle.message("dialog.ai.read.only.comment"))
      row(DataBundle.message("dialog.ai.access")) {
        // What the AI features and the MCP server can see of the connection.
        val access = comboBox(dev.restudio.data.ai.AiAccess.entries, com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: dev.restudio.data.ai.AiAccess ->
          DataBundle.message("dialog.ai.access." + it.name.lowercase())
        }).bindItem({ config.aiAccess }, { config.aiAccess = it ?: dev.restudio.data.ai.AiAccess.DEFAULT }).component
        label(DataBundle.message("dialog.ai.sample.rows"))
        intTextField(1..50).bindIntText(config::aiSampleRows).columns(4)
          .enabledIf(object : ComponentPredicate() {
            override fun invoke() = access.selectedItem.let { it == dev.restudio.data.ai.AiAccess.SAMPLE_ROWS || it == dev.restudio.data.ai.AiAccess.DEFAULT }
            override fun addListener(listener: (Boolean) -> Unit) = access.addItemListener { listener(invoke()) }
          })
      }.rowComment(DataBundle.message("dialog.ai.access.comment"))
    }.apply {
      expanded = config.hasEnvironment
      addExpandedListener { SwingUtilities.invokeLater(::fitHeight) }
    }
    row(DataBundle.message("dialog.query.timeout")) {
      intTextField(0..86_400).bindIntText(config::queryTimeout).columns(6).comment(DataBundle.message("dialog.query.timeout.comment"))
    }
  }

  init {
    title = DataBundle.message(if (config.id.isEmpty()) "dialog.title.add" else "dialog.title.edit")
    updateUrlComment()
    updateLabels()
    // A new connection gets the default port of the kind that the user selects.
    kindBox.addItemListener {
      val kind = kindBox.selectedItem as DataKind
      updateUrlComment()
      updateLabels()
      if (DataKind.entries.any { it.defaultPort.toString() == portText } || portText.isEmpty()) {
        portField.text = kind.defaultPort.toString()
      }
      SwingUtilities.invokeLater(::fitHeight)
    }
    for (box in listOf(loginBox, networkBox)) box.addItemListener { SwingUtilities.invokeLater(::fitHeight) }
    customColor.isSelected = config.color.isNotBlank()
    colorPanel.selectedColor = ConnectionDecor.color(config)
    colorPanel.isEnabled = customColor.isSelected
    customColor.addItemListener {
      colorPanel.isEnabled = customColor.isSelected
      if (!customColor.isSelected) colorPanel.selectedColor = typeColor()
    }
    // A new type gives its defaults: the color, the confirmation and the read-only mode.
    typeBox.addItemListener {
      if (it.stateChange != java.awt.event.ItemEvent.SELECTED) return@addItemListener
      if (!guessing) typeChosen = true
      val type = typeBox.selectedItem as ConnectionType
      if (!customColor.isSelected) colorPanel.selectedColor = typeColor()
      confirmBox.isSelected = type.defaultConfirmWrites
      readOnlyBox.isSelected = type.defaultReadOnly
    }
    // A name or a host such as "orders-prod" sets the type, until the user chooses one.
    val guess = object : com.intellij.ui.DocumentAdapter() {
      override fun textChanged(e: javax.swing.event.DocumentEvent) {
        if (typeChosen) return
        val probe = ConnectionConfig().also { it.name = nameField.text; it.host = hostField.text; it.url = urlField.text }
        val type = ConnectionType.guess(probe) ?: ConnectionType.NONE
        if (typeBox.selectedItem == type) return
        guessing = true
        try {
          typeBox.selectedItem = type
        }
        finally {
          guessing = false
        }
      }
    }
    listOf(nameField, hostField, urlField).forEach { it.document.addDocumentListener(guess) }
    init()
    SwingUtilities.invokeLater(::fitHeight)
  }

  private fun typeColor() = ConnectionDecor.color(ConnectionConfig().also { it.connectionType = typeBox.selectedItem as ConnectionType })

  /** The form scrolls, because it can be higher than the screen. */
  override fun createCenterPanel(): JComponent {
    content.registerValidators(disposable)
    // The scroll bar is over the content, so the fields leave room for it.
    content.border = JBUI.Borders.emptyRight(12)
    return JBScrollPane(content, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER).apply {
      border = JBUI.Borders.empty()
    }
  }

  /**
   * Each type has its own rows, so the window gets a new height. The first pass gives the comments their width, and the
   * second pass reads the height of their wrapped lines.
   */
  private fun fitHeight() {
    if (isDisposed) return
    repeat(2) {
      pack()
      validate()
    }
    // The window stays on the screen. The form scrolls when it is higher.
    val screen = ScreenUtil.getScreenRectangle(window)
    val bounds = window.bounds
    bounds.height = minOf(bounds.height, screen.height * 9 / 10)
    // The window grows down, so a window near the bottom of the screen moves up.
    ScreenUtil.moveToFit(bounds, screen, null)
    if (bounds != window.bounds) window.bounds = bounds
  }

  /** The button is next to OK, so it stays visible when the fields of a type make the form longer. */
  override fun createLeftSideActions(): Array<Action> = arrayOf(object : DialogWrapperAction(DataBundle.message("dialog.test")) {
    override fun doAction(e: ActionEvent) = testConnection()
  })

  private fun updateLabels() {
    val consul = kindBox.selectedItem == DataKind.CONSUL
    databaseLabel.text = DataBundle.message(when {
      consul -> "dialog.consul.datacenter"
      kindBox.selectedItem == DataKind.KIBANA -> "dialog.kibana.space"
      kindBox.selectedItem == DataKind.RABBITMQ -> "dialog.rabbit.vhost"
      else -> "dialog.database"
    })
    passwordLabel.text = DataBundle.message(if (consul) "dialog.consul.token" else "dialog.password")
  }

  private fun updateUrlComment() {
    val examples = when (kindBox.selectedItem as DataKind) {
      DataKind.POSTGRESQL -> "postgresql://user:password@host:5432/db, jdbc:postgresql://host1:5432,host2:5432/db?targetServerType=primary"
      DataKind.MYSQL -> "mysql://user:password@host:3306/db, jdbc:mysql://host:3306/db"
      DataKind.ORACLE -> "jdbc:oracle:thin:@(DESCRIPTION=...)"
      DataKind.SQLSERVER -> "jdbc:sqlserver://host:1433;databaseName=db;multiSubnetFailover=true"
      DataKind.REDIS -> "redis://host:6379/0, rediss://..., redis-sentinel://host:26379#master"
      DataKind.MONGODB -> "mongodb://host1,host2/?replicaSet=rs0, mongodb+srv://cluster.example.com"
      else -> ""
    }
    urlComment.text = DataBundle.message("dialog.url.comment", examples)
  }

  override fun doValidate(): ValidationInfo? {
    content.validateAll().firstOrNull()?.let { return it }
    content.apply()
    if (config.name.isBlank()) return ValidationInfo(DataBundle.message("dialog.error.name"))
    if (config.usesUrl && config.kind.urlSchemes.none { config.url.trim().startsWith(it) }) {
      return ValidationInfo(DataBundle.message("dialog.error.url", config.kind.urlSchemes.joinToString()), urlField)
    }
    if (config.usesTunnel && (config.usesUrl || config.endpoints().size > 1)) return ValidationInfo(DataBundle.message("ssh.error.cluster"))
    // The port field is checked only when the user types one. An empty field falls back to the default port of the
    // kind (see apply). SQLite and Kubernetes have no port. A URL or a host list ("host:port,...") carries the port, so
    // the separate field is not needed then.
    val port = portText.toIntOrNull()
    if (config.kind.defaultPort > 0 && !config.usesUrl && portText.isNotBlank() && (port == null || port !in 1..65535)) {
      return ValidationInfo(DataBundle.message("dialog.error.port"), portField)
    }
    if (config.kind.usesFile && config.file.isBlank()) return ValidationInfo(DataBundle.message("dialog.error.file"))
    if (config.usesSsh && sshPortField.text.trim().toIntOrNull() !in 1..65535) return ValidationInfo(DataBundle.message("dialog.error.port"))
    if (config.sshEnabled && config.sshHost.isBlank() && !config.kind.usesFile) return ValidationInfo(DataBundle.message("dialog.error.ssh.host"))
    if (!config.kind.usesFile) networkError()?.let { return ValidationInfo(DataBundle.message(it)) }
    return null
  }

  /** The key of the message for a missing value in the network or the login settings. */
  private fun networkError(): String? = when {
    config.login.needsReference && config.loginReference.isBlank() -> "login.error.reference"
    config.networkOf.isNotEmpty() -> null
    config.usesTunnel && config.login == LoginSource.KERBEROS -> "login.error.kerberos.tunnel"
    config.route.isProxy && config.proxyHost.isBlank() -> "net.error.proxy.host"
    config.route == NetworkRoute.KUBERNETES && config.kubeResource.isBlank() -> "net.error.kube"
    config.route == NetworkRoute.AWS_SSM && config.awsTarget.isBlank() -> "net.error.ssm"
    config.usesSsh && config.route != NetworkRoute.DIRECT && !config.route.isProxy -> "net.error.two"
    else -> null
  }

  private fun applyKube() {
    for ((field, active) in kubeFields) if (active()) field.third(field.first.text.trim())
  }

  override fun doOKAction() {
    content.apply()
    applyKube()
    config.port = portText.toIntOrNull() ?: config.kind.defaultPort
    config.sshPort = sshPortField.text.trim().toIntOrNull() ?: 22
    config.color = colorPanel.selectedColor?.takeIf { customColor.isSelected }?.let { "#" + com.intellij.ui.ColorUtil.toHex(it) }.orEmpty()
    config.group = (groupBox.editor.item as? String).orEmpty().trim()
    super.doOKAction()
  }

  private fun testConnection() {
    content.apply()
    applyKube()
    val probe = config.copy().also {
      it.port = portText.toIntOrNull() ?: it.kind.defaultPort
      it.sshPort = sshPortField.text.trim().toIntOrNull() ?: 22
    }
    val typed = password
    val typedSsh = sshSecret.ifEmpty { null }
    val typedProxy = proxyPassword
    val error = runWithModalProgressBlocking(project, DataBundle.message("dialog.test.progress")) {
      withContext(Dispatchers.IO) {
        runCatching { DataConnector.connect(probe, typed, typedSsh, typedProxy).close() }.exceptionOrNull()
      }
    }
    if (error == null) Messages.showInfoMessage(content, DataBundle.message("dialog.test.ok"), DataBundle.message("dialog.test.title"))
    else Messages.showErrorDialog(content, error.message ?: error.javaClass.simpleName, DataBundle.message("dialog.test.title"))
  }
}
