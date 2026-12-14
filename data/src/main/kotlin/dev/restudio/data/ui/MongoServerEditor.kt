package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import dev.restudio.data.DataBundle
import dev.restudio.data.mongo.MongoServerData
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JComponent
import javax.swing.JPanel

/** The server tab of a MongoDB connection: the users of all databases, and the running operations with kill. */
class MongoServerEditor(project: Project, file: SourceFile) : SourceEditor(project, file) {
  private val tabs = JBTabbedPane()
  private val users = ResultView()
  private val operations = ResultView()
  private val showAll = JBCheckBox(DataBundle.message("mongo.server.ops.all"))

  init {
    tabs.addTab(DataBundle.message("mongo.server.users"), JPanel(BorderLayout()).apply {
      add(toolbar("ReStudioMongoUsers", listOf(action("data.editor.refresh", AllIcons.Actions.Refresh) { loadUsers() }.withShortcut(DataShortcut.REFRESH, users.table)), users.table), BorderLayout.NORTH)
      add(JBScrollPane(users.table), BorderLayout.CENTER)
    })
    val opsBar = JPanel(BorderLayout()).apply {
      add(toolbar("ReStudioMongoOps", listOf(
        action("data.editor.refresh", AllIcons.Actions.Refresh) { loadOperations() }.withShortcut(DataShortcut.REFRESH, operations.table),
        action("mongo.server.kill", AllIcons.Actions.Suspend, { operations.table.selectedRowCount > 0 }) { kill() },
      ), operations.table), BorderLayout.WEST)
      add(JPanel(FlowLayout(FlowLayout.LEFT)).apply { add(showAll) }, BorderLayout.CENTER)
    }
    tabs.addTab(DataBundle.message("mongo.server.ops"), JPanel(BorderLayout()).apply {
      add(opsBar, BorderLayout.NORTH)
      add(JBScrollPane(operations.table), BorderLayout.CENTER)
    })
    showAll.addActionListener { loadOperations() }
    tabs.addChangeListener { if (tabs.selectedIndex == 0) loadUsers() else loadOperations() }
    content.add(tabs, BorderLayout.CENTER)
    loadUsers()
  }

  private fun loadUsers() = background({ MongoServerData(it).users() }) { users.set(it) }

  private fun loadOperations() {
    val all = showAll.isSelected
    background({ MongoServerData(it).operations(all) }) { operations.set(it) }
  }

  private fun kill() {
    val ids = operations.selectedAll(0).filterNotNull()
    if (ids.isEmpty()) return
    val question = DataBundle.message("mongo.server.kill.confirm", ids.joinToString(", "))
    if (Messages.showYesNoDialog(project, question, DataBundle.message("mongo.server.kill"), Messages.getWarningIcon()) != Messages.YES) return
    if (!allowWrite(confirmed = true)) return
    background({ session -> ids.forEach { MongoServerData(session).kill(it) } }) { loadOperations() }
  }

  override val loadedRows: Int get() = users.model.rowCount

  override fun getPreferredFocusedComponent(): JComponent = tabs
}
