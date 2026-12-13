package dev.restudio.data.grid

import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.api.EditTarget
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import dev.restudio.data.api.SqlStyle
import dev.restudio.data.model.DataSessions
import dev.restudio.data.model.Transactions
import dev.restudio.data.ui.CellErrors
import dev.restudio.data.ui.ConnectionDecor
import dev.restudio.data.ui.ResultTableModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.intellij.openapi.application.EDT
import java.awt.BorderLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.table.AbstractTableModel

/** The export of a result to a file and the import of a file into a table. */
object GridFiles {
  /** Asks for a file and writes [result] in the format of the file extension. */
  fun export(project: Project, result: QueryResult.Table, style: SqlStyle?, table: String?) {
    val extensions = GridExport.Format.entries.map { it.extension }.toTypedArray()
    val descriptor = FileSaverDescriptor(DataBundle.message("export.title"), DataBundle.message("export.description"))
      .apply { withExtensionFilter(DataBundle.message("export.filter"), *extensions) }
    val target = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project).save("result.csv") ?: return
    val path = target.file.toPath()
    val format = GridExport.format(path.fileName.toString())
    try {
      Files.write(path, GridExport.bytes(format, result, style ?: SqlStyle(), table ?: "\"result\""))
    }
    catch (e: IOException) {
      Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, DataBundle.message("export.title"))
    }
  }

  /** Reads a CSV, JSON or Excel file. Gives null when the user cancels. */
  fun chooseImport(project: Project): Pair<Path, GridImport.Data>? {
    val descriptor = FileChooserDescriptorFactory.singleFile().withExtensionFilter(DataBundle.message("import.filter"), "csv", "tsv", "txt", "json", "xlsx")
      .withTitle(DataBundle.message("import.title"))
    val file = FileChooser.chooseFile(descriptor, project, null) ?: return null
    val path = file.toNioPath()
    return try {
      path to read(path)
    }
    catch (e: Exception) {
      Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, DataBundle.message("import.title"))
      null
    }
  }

  fun read(path: Path): GridImport.Data {
    if (path.fileName.toString().endsWith(".xlsx", ignoreCase = true)) return XlsxReader.read(path)
    val text = Files.readString(path).removePrefix("﻿")
    return if (path.fileName.toString().endsWith(".json", ignoreCase = true)) GridImport.json(text) else GridImport.csv(text)
  }

  /**
   * Imports the rows of a file into the table of [target]: the user picks the file, checks the column mapping and the
   * first rows, and the rows go to the database in one transaction. [done] gets the number of rows.
   */
  fun import(project: Project, connectionId: String, target: EditTarget, tableColumns: List<String>, done: (Int) -> Unit) {
    val (path, data) = chooseImport(project) ?: return
    val dialog = ImportDialog(project, path.fileName.toString(), data, tableColumns)
    if (!dialog.showAndGet()) return
    if (!ConnectionDecor.allowWrite(project, connectionId)) return
    val mapping = dialog.mapping
    val sessions = DataSessions.getInstance(project)
    sessions.scope.launch {
      val rows = GridImport.inserts(data, mapping)
      val errors = GridImport.errors(rows, target.types)
      if (errors.isNotEmpty()) {
        withContext(Dispatchers.EDT) {
          Messages.showErrorDialog(project, CellErrors.text(errors, DataBundle.message("type.error.import")), DataBundle.message("type.error.title"))
        }
        return@launch
      }
      val edits = rows.map { RowEdit.Insert(it) }
      val result = runCatching { sessions.use(connectionId) { it.applyEdits(target, edits) } }
      if (result.isSuccess) Transactions.getInstance(project).markWrite(connectionId)
      withContext(Dispatchers.EDT) {
        result.onSuccess(done)
        result.onFailure { Messages.showErrorDialog(project, it.message ?: it.javaClass.simpleName, DataBundle.message("import.title")) }
      }
    }
  }
}

/** Shows the column mapping and the first rows of a file before the import. */
class ImportDialog(project: Project, fileName: String, private val data: GridImport.Data, tableColumns: List<String>) : DialogWrapper(project) {
  private val skip = DataBundle.message("import.skip")
  private val boxes = GridImport.mapping(data.columns, tableColumns).map { mapped ->
    ComboBox((listOf(skip) + tableColumns).toTypedArray()).apply { selectedItem = mapped ?: skip }
  }

  init {
    title = DataBundle.message("import.dialog.title", fileName)
    setOKButtonText(DataBundle.message("import.ok", data.rows.size))
    init()
  }

  override fun createCenterPanel(): JComponent {
    val mapping = JPanel(GridBagLayout())
    val c = GridBagConstraints().apply { anchor = GridBagConstraints.WEST; insets = JBUI.insets(2, 4) }
    data.columns.forEachIndexed { i, column ->
      mapping.add(JBLabel(column), c.apply { gridx = 0; gridy = i; weightx = 0.0; fill = GridBagConstraints.NONE })
      mapping.add(boxes[i], c.apply { gridx = 1; gridy = i; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL })
    }
    val preview = object : AbstractTableModel() {
      override fun getRowCount() = minOf(data.rows.size, PREVIEW_ROWS)
      override fun getColumnCount() = data.columns.size
      override fun getColumnName(column: Int) = data.columns[column]
      override fun getValueAt(row: Int, column: Int): Any = data.rows[row].getOrNull(column) ?: ResultTableModel.NULL
    }
    return JPanel(BorderLayout(0, JBUI.scale(8))).apply {
      add(JBScrollPane(mapping).apply { preferredSize = JBUI.size(520, 180) }, BorderLayout.NORTH)
      add(JBScrollPane(JBTable(preview)).apply { preferredSize = JBUI.size(520, 200) }, BorderLayout.CENTER)
    }
  }

  /** The table column of each file column, or null to skip it. */
  val mapping: List<String?> get() = boxes.map { (it.selectedItem as String).takeIf { name -> name != skip } }

  private companion object {
    const val PREVIEW_ROWS = 20
  }
}
