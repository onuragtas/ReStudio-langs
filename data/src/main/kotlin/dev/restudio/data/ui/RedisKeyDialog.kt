package dev.restudio.data.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.AlignY
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import dev.restudio.data.DataBundle
import dev.restudio.data.redis.RedisKeyCommands
import dev.restudio.data.redis.RedisKeyType
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JEditorPane
import com.intellij.openapi.ui.ComboBox

/** Asks for a new Redis key: its name, its type, its value and an optional TTL. [prefix] is the start of the name. */
class RedisKeyDialog(project: Project, prefix: String) : DialogWrapper(project) {
  private val nameField = JBTextField(prefix)
  private val typeBox = ComboBox(DefaultComboBoxModel(RedisKeyType.entries.toTypedArray()))
  private val valueArea = JBTextArea(8, 40)
  private val ttlField = JBTextField()
  private lateinit var valueComment: JEditorPane

  /** The commands of the key. [doValidate] checks them, so they are known after OK. */
  var commands: List<String> = emptyList()
    private set

  val keyName: String get() = nameField.text.trim()

  init {
    title = DataBundle.message("redis.key.new.title")
    typeBox.addActionListener { updateComment() }
    init()
    // The name starts with the prefix of the group; the caret goes after it, so typing does not replace it.
    nameField.addFocusListener(object : java.awt.event.FocusAdapter() {
      override fun focusGained(e: java.awt.event.FocusEvent) {
        javax.swing.SwingUtilities.invokeLater { nameField.select(nameField.text.length, nameField.text.length) }
      }
    })
    updateComment()
  }

  override fun createCenterPanel(): JComponent = panel {
    row(DataBundle.message("redis.key.name")) { cell(nameField).align(AlignX.FILL).focused() }
    row(DataBundle.message("redis.key.type")) { cell(typeBox) }
    row(DataBundle.message("redis.key.value")) {
      valueComment = scrollCell(valueArea).align(AlignX.FILL).align(AlignY.FILL).comment(" ").comment!!
    }.resizableRow()
    row(DataBundle.message("redis.key.ttl")) {
      cell(ttlField).columns(10).comment(DataBundle.message("redis.key.ttl.comment"))
    }
  }

  override fun getPreferredFocusedComponent(): JComponent = nameField

  override fun doValidate(): ValidationInfo? {
    val ttl = ttlField.text.trim().takeIf { it.isNotEmpty() }?.let {
      it.toLongOrNull() ?: return ValidationInfo(DataBundle.message("redis.key.error.ttl"), ttlField)
    }
    return runCatching { RedisKeyCommands.create(keyName, typeBox.item, valueArea.text, ttl) }
      .onSuccess { commands = it }
      .exceptionOrNull()?.let { ValidationInfo(it.message.orEmpty(), if (keyName.isEmpty()) nameField else valueArea) }
  }

  private fun updateComment() {
    valueComment.text = DataBundle.message("redis.key.value.${typeBox.item.id}")
  }
}
