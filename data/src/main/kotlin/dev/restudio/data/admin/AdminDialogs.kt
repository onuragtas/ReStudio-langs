package dev.restudio.data.admin

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.jdbc.JdbcDialect
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.JComponent
import javax.swing.JPanel

/** Shows the SQL of a change before it runs. OK runs the SQL. */
class SqlPreviewDialog(project: Project, title: String, sql: String) : DialogWrapper(project) {
  private val text = JBTextArea(sql).apply {
    isEditable = false
    font = JBUI.Fonts.create(java.awt.Font.MONOSPACED, font.size)
  }

  init {
    this.title = title
    setOKButtonText(DataBundle.message("admin.preview.run"))
    init()
  }

  override fun createCenterPanel(): JComponent = JBScrollPane(text).apply { preferredSize = Dimension(JBUI.scale(560), JBUI.scale(160)) }
}

/** Asks for a new user: the name, the host (MySQL), the password and the login right (PostgreSQL). */
class CreateUserDialog(project: Project, private val dialect: JdbcDialect) : DialogWrapper(project) {
  private val name = JBTextField(24)
  private val host = JBTextField("%", 24)
  private val password = JBPasswordField()
  private val login = JBCheckBox(DataBundle.message("admin.user.login"), true)

  init {
    title = DataBundle.message("admin.user.create")
    init()
  }

  val account: Account get() = Account(name.text.trim(), if (dialect == JdbcDialect.MYSQL) host.text.trim().ifEmpty { "%" } else "")
  val secret: String get() = String(password.password)
  val canLogin: Boolean get() = login.isSelected

  override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
    .addLabeledComponent(DataBundle.message("admin.user.name"), name)
    .apply { if (dialect == JdbcDialect.MYSQL) addLabeledComponent(DataBundle.message("admin.user.host"), host) }
    .addLabeledComponent(DataBundle.message("admin.user.password"), password)
    .apply { if (dialect == JdbcDialect.POSTGRESQL) addComponent(login) }
    .panel

  override fun getPreferredFocusedComponent(): JComponent = name

  override fun doValidate(): ValidationInfo? =
    if (name.text.isBlank()) ValidationInfo(DataBundle.message("admin.user.name.empty"), name) else null
}

/**
 * Asks for the privileges, the schema and the table of a grant or a revoke. An empty table means all the tables of the
 * schema.
 */
class GrantDialog(project: Project, account: Account, schemas: List<SchemaRef>, selected: String?, revoke: Boolean) : DialogWrapper(project) {
  private val schema = ComboBox(schemas.map { it.name }.toTypedArray()).apply {
    isEditable = true
    selected?.let { selectedItem = it }
  }
  private val table = JBTextField(24).apply { emptyText.text = DataBundle.message("admin.grant.table.all") }
  private val boxes = AdminSql.PRIVILEGES.map { JBCheckBox(it, it == "SELECT") }

  init {
    title = DataBundle.message(if (revoke) "admin.revoke.title" else "admin.grant.title", account.toString())
    init()
  }

  val privileges: List<String> get() = boxes.filter { it.isSelected }.map { it.text }
  val schemaName: String get() = (schema.editor.item ?: schema.selectedItem)?.toString()?.trim().orEmpty()
  val tableName: String? get() = table.text.trim().ifEmpty { null }

  override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
    .addLabeledComponent(DataBundle.message("admin.grant.privileges"), JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply { boxes.forEach(::add) })
    .addLabeledComponent(DataBundle.message("admin.grant.schema"), schema)
    .addLabeledComponent(DataBundle.message("admin.grant.table"), table)
    .panel

  override fun doValidate(): ValidationInfo? = when {
    privileges.isEmpty() -> ValidationInfo(DataBundle.message("admin.grant.none"), boxes.first())
    schemaName.isEmpty() -> ValidationInfo(DataBundle.message("admin.grant.schema.empty"), schema)
    else -> null
  }
}
