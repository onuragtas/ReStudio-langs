package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.InplaceButton
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.mongo.MongoFilterBuilder
import dev.restudio.data.mongo.MongoFilterBuilder.Condition
import dev.restudio.data.mongo.MongoFilterBuilder.Operator
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Dimension
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.event.DocumentEvent

/**
 * The visual query builder of the collection editor. Each row is a field, an operator and a value; the rows make the
 * filter JSON with [MongoFilterBuilder]. The preview under the rows shows the filter.
 */
class MongoQueryBuilderDialog(project: Project, private val fields: List<String>) : DialogWrapper(project) {
  private val rows = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
  private val conditions = mutableListOf<Row>()
  private val all = JBRadioButton(DataBundle.message("mongo.builder.all"), true)
  private val any = JBRadioButton(DataBundle.message("mongo.builder.any"))
  private val preview = JBLabel().apply { componentStyle = com.intellij.util.ui.UIUtil.ComponentStyle.SMALL }

  private inner class Row {
    val field = ComboBox(DefaultComboBoxModel(fields.toTypedArray())).apply {
      isEditable = true
      selectedItem = ""
      preferredSize = Dimension(JBUI.scale(180), preferredSize.height)
    }
    val operator = ComboBox(DefaultComboBoxModel(Operator.entries.toTypedArray()))
    val value = JBTextField(18)
    val panel = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0))

    init {
      panel.add(field)
      panel.add(operator)
      panel.add(value)
      panel.add(InplaceButton(DataBundle.message("mongo.builder.remove"), AllIcons.General.Remove) { remove(this) })
      field.addActionListener { update() }
      (field.editor.editorComponent as? javax.swing.text.JTextComponent)?.document?.addDocumentListener(listener)
      operator.addActionListener {
        value.isEnabled = (operator.item ?: Operator.EQ).needsValue
        update()
      }
      value.document.addDocumentListener(listener)
    }

    fun condition() = Condition((field.editor.item as? String ?: field.item.orEmpty()).trim(), operator.item ?: Operator.EQ, value.text)
  }

  private val listener = object : DocumentAdapter() {
    override fun textChanged(e: DocumentEvent) = update()
  }

  init {
    title = DataBundle.message("mongo.builder.title")
    ButtonGroup().apply { add(all); add(any) }
    all.addActionListener { update() }
    any.addActionListener { update() }
    add()
    init()
  }

  private fun add() {
    val row = Row()
    conditions += row
    rows.add(row.panel)
    rows.revalidate()
    update()
  }

  private fun remove(row: Row) {
    conditions -= row
    rows.remove(row.panel)
    rows.revalidate()
    rows.repaint()
    update()
  }

  /** The filter JSON of the rows. */
  val filter: String get() = MongoFilterBuilder.build(conditions.map { it.condition() }, all.isSelected)

  private fun update() {
    preview.text = filter
  }

  override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
    add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
      add(JBLabel(DataBundle.message("mongo.builder.match")))
      add(all)
      add(any)
    }, BorderLayout.NORTH)
    add(JBScrollPane(JPanel(BorderLayout()).apply { add(rows, BorderLayout.NORTH) }).apply {
      preferredSize = Dimension(JBUI.scale(560), JBUI.scale(200))
    }, BorderLayout.CENTER)
    add(JPanel(BorderLayout(0, JBUI.scale(4))).apply {
      add(ActionLink(DataBundle.message("mongo.builder.add")) { add() }, BorderLayout.NORTH)
      add(preview, BorderLayout.CENTER)
    }, BorderLayout.SOUTH)
  }
}
