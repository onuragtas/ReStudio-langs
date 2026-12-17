package dev.restudio.data.grid

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.EDT
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.PopupHandler
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.geo.MapData
import dev.restudio.data.geo.MapDialog
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.Relation
import dev.restudio.data.api.RowEdit
import dev.restudio.data.api.SqlStyle
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataSessions
import dev.restudio.data.ui.DataShortcut
import dev.restudio.data.ui.withShortcut
import dev.restudio.data.ui.ResultCellRenderer
import dev.restudio.data.ui.ResultTableModel
import dev.restudio.data.ui.TableDataFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Color
import java.awt.datatransfer.DataFlavor
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.UUID
import javax.swing.RowFilter
import javax.swing.JLabel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.TableModelEvent
import javax.swing.table.TableCellRenderer
import javax.swing.table.TableColumn
import javax.swing.table.TableRowSorter

/**
 * The features of a result table that the data editor and the console share: undo and redo, the SQL preview, the
 * filters and the search, the sort, the foreign keys, the column manager, the color rules, the record view, the
 * aggregates of the selection and the row tools (clone, paste, set value, macros, generated SQL).
 *
 * The host gives the table and the model, and adds [toolbarActions], [search] and [aggregates] to its layout.
 */
class DataGrid(
  private val project: Project,
  private val connectionId: String,
  val table: JBTable,
  val model: ResultTableModel,
  private val host: Host,
) {
  /** What the grid needs from its editor. */
  interface Host {
    /** The table node of the rows, when the editor knows it. The console gives null, and the grid asks the session. */
    val node: DataNode? get() = null

    /** The filter of the rows in the database, or null when the host filters only the shown rows. */
    val serverFilter: ServerFilter? get() = null

    /** Reads the rows again, for example after an import. */
    fun reload() = Unit
  }

  /** The WHERE and ORDER BY boxes of the data editor. A change reads the rows again. */
  interface ServerFilter {
    var where: String
    var orderBy: String

    /** The ORDER BY text of the shown rows. It can differ from [orderBy] while the user types. */
    val loadedOrderBy: String get() = orderBy
  }

  val history = GridHistory(model)
  private val sessions = DataSessions.getInstance(project)

  /** The quoting of the session, or null for a source without SQL. It loads after the first result. */
  var style: SqlStyle? = null
    private set

  /** The table of the rows. */
  var node: DataNode? = null
    private set

  /** The foreign keys from and to [node]. */
  var relations: List<Relation> = emptyList()
    private set
  private val relationCache = HashMap<DataNode, List<Relation>>()

  /** The search text and the filters of the shown rows. */
  val search = SearchTextField(false).apply { textEditor.columns = 14 }
  private val cellFilters = ArrayList<CellFilter>()
  private val valueFilters = HashMap<String, Set<String?>>()

  /** The color rules of the rows. */
  val colorRules = ArrayList<ColorRule>()

  /** The display form of each column by name. */
  val transforms = HashMap<String, ValueTransform>()

  /** The relation hints: for a foreign key column, the label of the referenced row by the cell value. */
  private val hints = HashMap<String, Map<String, String>>()

  /** The hidden columns by name. They stay hidden when new rows come. */
  val hiddenColumns = LinkedHashSet<String>()
  private var hideEmpty = false

  /** The count, sum, average, minimum and maximum of the selected cells. */
  val aggregates = JBLabel().apply {
    foreground = JBColor.GRAY
    border = JBUI.Borders.empty(2, 8)
  }

  private val sorter = object : TableRowSorter<ResultTableModel>(model) {
    // The data editor sorts in the database, by its ORDER BY. The console sorts the shown rows.
    override fun isSortable(column: Int) = host.serverFilter == null
    override fun getComparator(column: Int): Comparator<*> = CELL_ORDER
    override fun useToString(column: Int) = false

    // A click cycles the order of the column: ascending, descending, none.
    override fun toggleSortOrder(column: Int) {
      if (sortDirection(column) == false) sortKeys = emptyList() else super.toggleSortOrder(column)
    }
  }

  // The result.

  private fun resultChanged() {
    applyHiddenColumns()
    applyRowFilter()
    updateAggregates()
    loadContext()
  }

  /** Loads the quoting, the table and the relations of the result in the background. */
  private fun loadContext() {
    val target = model.table?.editTarget
    val known = host.node
    // The data editor knows its table, so a new page needs only new hints.
    if (style != null && known != null && node == known) return loadHints()
    sessions.scope.launch {
      val context = runCatching {
        sessions.use(connectionId) { session ->
          val sqlStyle = session.sqlStyle() ?: return@use null
          val tableNode = known ?: target?.let(session::tableNode)
          val found = tableNode?.let { relationCache[it] ?: session.relations(it) }
          Triple(sqlStyle, tableNode, found.orEmpty())
        }
      }.getOrNull()
      withContext(Dispatchers.EDT) {
        if (context == null) return@withContext
        style = context.first
        node = context.second
        context.second?.let { relationCache[it] = context.third }
        relations = context.third + VirtualRelations.of(connectionId, context.second)
        loadHints()
      }
    }
  }

  /**
   * Loads the relation hints of the shown rows: for each foreign key of one column, the first text column of the
   * referenced rows. It needs one query for each foreign key.
   */
  private fun loadHints() {
    hints.clear()
    val node = node ?: return
    val style = style ?: return
    val names = columnNames()
    val keys = relations.filter { it.from.path == node.path && it.fromColumns.size == 1 && it.fromColumns[0] in names }
    if (keys.isEmpty() || model.rowCount == 0) return
    val requests = keys.mapNotNull { relation ->
      val column = names.indexOf(relation.fromColumns[0])
      val values = (0 until model.rowCount).mapNotNull { model.valueOrNull(it, column) }.distinct().take(MAX_HINTS)
      if (values.isEmpty()) null else Triple(relation, values, SqlFilters.oneOf(style, relation.toColumns[0], values))
    }
    val result = model.table
    sessions.scope.launch {
      val found = HashMap<String, Map<String, String>>()
      for ((relation, values, where) in requests) {
        runCatching {
          sessions.use(connectionId) { session ->
            val query = session.pageQuery(relation.to, where, "", values.size, 0) ?: return@use
            val rows = session.execute(query) as? QueryResult.Table ?: return@use
            val key = rows.columns.indexOf(relation.toColumns[0])
            // The label is the first column that is not the key and has a text that is not a number.
            val label = rows.columns.indices.firstOrNull { c -> c != key && rows.rows.any { row -> row[c]?.let { it.isNotBlank() && it.toBigDecimalOrNull() == null } == true } }
            if (key >= 0 && label != null) {
              found[relation.fromColumns[0]] = rows.rows.mapNotNull { row -> row[key]?.let { k -> row[label]?.let { k to it } } }.toMap()
            }
          }
        }
      }
      withContext(Dispatchers.EDT) {
        if (model.table !== result) return@withContext
        hints.putAll(found)
        table.repaint()
      }
    }
  }

  /** The shown text of a cell: the display form of its column, and the relation hint after a foreign key value. */
  private fun display(row: Int, column: Int, text: String): String {
    val name = model.getColumnName(column)
    val shown = transforms[name]?.apply(text) ?: text
    val hint = hints[name]?.get(text) ?: return shown
    return "$shown  · $hint"
  }

  /** The relation hint of a cell, or null. For the tests. */
  fun hint(row: Int, column: Int): String? = model.valueOrNull(row, column)?.let { hints[model.getColumnName(column)]?.get(it) }

  // The selection.

  private fun selectedModelRows(): List<Int> = table.selectedRows.map(table::convertRowIndexToModel).filter { it in 0 until model.rowCount }

  private fun selectedCells(): List<Pair<Int, Int>> {
    val rows = table.selectedRows
    val columns = table.selectedColumns
    return rows.flatMap { row -> columns.map { column -> table.convertRowIndexToModel(row) to table.convertColumnIndexToModel(column) } }
  }

  private fun focusCell(): Pair<Int, Int>? {
    val row = table.selectedRow
    val column = table.selectedColumn
    if (row < 0 || column < 0) return null
    return table.convertRowIndexToModel(row) to table.convertColumnIndexToModel(column)
  }

  private fun columnNames(): List<String> = (0 until model.columnCount).map(model::getColumnName)

  private fun rowValues(row: Int): Map<String, String?> = columnNames().withIndex().associate { (i, name) -> name to model.valueOrNull(row, i) }

  private fun updateAggregates() {
    val cells = selectedCells()
    aggregates.text = if (cells.size < 2) "" else Aggregates.of(cells.map { (row, column) -> model.valueOrNull(row, column) }).statusText()
  }

  // The filters and the search of the shown rows.

  private fun applyRowFilter() {
    val text = search.text.trim()
    val filters = cellFilters.toList()
    val values = valueFilters.toMap()
    if (text.isEmpty() && filters.isEmpty() && values.isEmpty()) {
      sorter.rowFilter = null
      return
    }
    val columns = columnNames()
    sorter.rowFilter = object : RowFilter<ResultTableModel, Int>() {
      override fun include(entry: Entry<out ResultTableModel, out Int>): Boolean {
        val row = entry.identifier
        if (text.isNotEmpty() && columns.indices.none { model.valueOrNull(row, it)?.contains(text, ignoreCase = true) == true }) return false
        for (filter in filters) {
          val index = columns.indexOf(filter.column)
          if (index >= 0 && !filter.comparison.test(model.valueOrNull(row, index), filter.value)) return false
        }
        for ((column, allowed) in values) {
          val index = columns.indexOf(column)
          if (index >= 0 && model.valueOrNull(row, index) !in allowed) return false
        }
        return true
      }
    }
  }

  /** Filters by the focused cell. The data editor adds the condition to its WHERE; the console hides the other rows. */
  fun filterByCell(comparison: Comparison) {
    val (row, column) = focusCell() ?: return
    val name = model.getColumnName(column)
    val value = model.valueOrNull(row, column)
    val server = host.serverFilter
    val style = style
    if (server != null && style != null) {
      server.where = SqlFilters.and(server.where, comparison.sql(style, name, value))
      return
    }
    cellFilters += CellFilter(name, comparison, value)
    applyRowFilter()
  }

  fun clearFilters() {
    cellFilters.clear()
    valueFilters.clear()
    search.text = ""
    applyRowFilter()
  }

  /** True when the shown rows have a filter of the grid. */
  val hasRowFilter: Boolean get() = cellFilters.isNotEmpty() || valueFilters.isNotEmpty() || search.text.isNotBlank()

  /** The filter by values of [column]: a list of the distinct values. The data editor reads them from the database. */
  fun filterByValues(column: Int) {
    val name = model.getColumnName(column)
    val server = host.serverFilter
    val node = node ?: host.node
    if (server != null && node != null) {
      val where = server.where
      sessions.scope.launch {
        val values = runCatching {
          sessions.use(connectionId) { session ->
            val query = session.distinctQuery(node, name, where, MAX_VALUES) ?: return@use null
            (session.execute(query) as? QueryResult.Table)?.rows?.map { it.firstOrNull() }
          }
        }
        withContext(Dispatchers.EDT) {
          values.exceptionOrNull()?.let { return@withContext Messages.showErrorDialog(project, it.message, DataBundle.message("grid.filter.values")) }
          val list = values.getOrNull() ?: return@withContext
          val dialog = ValuesDialog(project, name, list)
          val style = style ?: return@withContext
          if (dialog.showAndGet() && dialog.selected.size < list.size) server.where = SqlFilters.and(where, SqlFilters.oneOf(style, name, dialog.selected))
        }
      }
      return
    }
    val list = (0 until model.rowCount).map { model.valueOrNull(it, column) }.distinct().sortedWith(nullsFirst(naturalOrder()))
    val dialog = ValuesDialog(project, name, list)
    if (!dialog.showAndGet()) return
    if (dialog.selected.size == list.size) valueFilters.remove(name) else valueFilters[name] = dialog.selected.toSet()
    applyRowFilter()
  }

  // The sort.

  /** Sorts by [column]: ascending, then descending, then no order. The data editor sorts in the database. */
  fun sortBy(column: Int, ascending: Boolean?) {
    val server = host.serverFilter
    val style = style
    if (server != null && style != null) {
      val name = style.name(model.getColumnName(column))
      server.orderBy = when (ascending) {
        true -> name
        false -> "$name DESC"
        null -> ""
      }
      table.tableHeader?.repaint()
      return
    }
    sorter.sortKeys = when (ascending) {
      null -> emptyList()
      else -> listOf(javax.swing.RowSorter.SortKey(column, if (ascending) javax.swing.SortOrder.ASCENDING else javax.swing.SortOrder.DESCENDING))
    }
  }

  /**
   * The order of the model [column]: true for ascending, false for descending, null for no order. The data editor
   * reads its ORDER BY box, and the console reads the sort of the shown rows.
   */
  fun sortDirection(column: Int): Boolean? {
    val server = host.serverFilter
    if (server != null) return SqlOrder.direction(server.loadedOrderBy, model.getColumnName(column), style)
    // As the platform header, only the first sort key shows.
    val key = sorter.sortKeys.firstOrNull()?.takeIf { it.column == column } ?: return null
    return when (key.sortOrder) {
      javax.swing.SortOrder.ASCENDING -> true
      javax.swing.SortOrder.DESCENDING -> false
      else -> null
    }
  }

  /** The arrow of the header of the model [column] for its order, or null when the column has no order. */
  internal fun sortMark(column: Int): javax.swing.Icon? = when (sortDirection(column)) {
    true -> AllIcons.General.ArrowUp
    false -> AllIcons.General.ArrowDown
    null -> null
  }

  private fun installHeader() {
    val header = table.tableHeader
    // The header shows an arrow at the sorted columns. The data editor sorts in the database, so the row sorter
    // has no sort keys there, and the arrow comes from the ORDER BY box.
    val headerRenderer = header.defaultRenderer
    // Like DataGrip: an icon of the column kind before the name, and the filter and the order marks on the right.
    val marks = JLabel()
    val cell = javax.swing.JPanel(java.awt.BorderLayout()).apply { isOpaque = false }
    header.defaultRenderer = TableCellRenderer { owner, value, selected, focused, row, view ->
      val component = headerRenderer.getTableCellRendererComponent(owner, value, selected, focused, row, view)
      if (component !is JLabel || view < 0) return@TableCellRenderer component
      val column = owner.convertColumnIndexToModel(view)
      val name = model.getColumnName(column)
      component.icon = if (name in model.table?.editTarget?.keyColumns.orEmpty()) AllIcons.Nodes.Padlock else AllIcons.Nodes.DataColumn
      component.horizontalTextPosition = SwingConstants.TRAILING
      component.font = table.font
      cell.toolTipText = model.table?.editTarget?.types?.get(name)?.let { "$name: ${it.name}" }
      val sort = sortMark(column) ?: IconLoader.getDisabledIcon(AllIcons.ObjectBrowser.Sorted)
      val filter = if (name in valueFilters) AllIcons.General.Filter else IconLoader.getDisabledIcon(AllIcons.General.Filter)
      marks.icon = com.intellij.ui.RowIcon(filter, sort)
      cell.removeAll()
      cell.border = component.border
      component.border = null
      cell.add(component, java.awt.BorderLayout.CENTER)
      cell.add(marks, java.awt.BorderLayout.EAST)
      cell
    }
    var menuColumn = -1
    header.addMouseListener(object : MouseAdapter() {
      override fun mouseClicked(e: MouseEvent) {
        if (!SwingUtilities.isLeftMouseButton(e) || e.clickCount != 1) return
        val view = header.columnAtPoint(e.point).takeIf { it >= 0 } ?: return
        val column = table.convertColumnIndexToModel(view)
        // The filter mark is the second icon from the right. A click on it opens the value filter of the column.
        val fromRight = header.getHeaderRect(view).maxX - e.x
        val mark = JBUI.scale(MARK_WIDTH)
        if (fromRight > mark && fromRight <= 2 * mark + JBUI.scale(MARK_PADDING)) {
          filterByValues(column)
          return
        }
        // The console sorts the shown rows with the row sorter of the table.
        if (host.serverFilter == null || style == null) return
        // A click cycles the order of the column: ascending, descending, none.
        sortBy(column, when (sortDirection(column)) {
          true -> false
          false -> null
          null -> true
        })
      }

      override fun mousePressed(e: MouseEvent) {
        menuColumn = header.columnAtPoint(e.point).takeIf { it >= 0 }?.let(table::convertColumnIndexToModel) ?: -1
      }
    })
    val group = DefaultActionGroup(
      action("grid.sort.asc", null) { if (menuColumn >= 0) sortBy(menuColumn, true) },
      action("grid.sort.desc", null) { if (menuColumn >= 0) sortBy(menuColumn, false) },
      action("grid.sort.none", null) { if (menuColumn >= 0) sortBy(menuColumn, null) },
      Separator.getInstance(),
      action("grid.filter.values", AllIcons.General.Filter) { if (menuColumn >= 0) filterByValues(menuColumn) },
      action("grid.column.statistics", null) { if (menuColumn >= 0) showStatistics(menuColumn) },
      action("grid.column.hide", null) { if (menuColumn >= 0) hideColumn(model.getColumnName(menuColumn)) },
      DefaultActionGroup(DataBundle.message("grid.show"), true).apply {
        for (transform in ValueTransform.entries) {
          add(object : ToggleAction(DataBundle.message(transform.key)), DumbAware {
            override fun isSelected(e: AnActionEvent) =
              menuColumn >= 0 && (transforms[model.getColumnName(menuColumn)] ?: ValueTransform.TEXT) == transform
            override fun setSelected(e: AnActionEvent, state: Boolean) {
              if (menuColumn < 0) return
              val name = model.getColumnName(menuColumn)
              if (transform == ValueTransform.TEXT) transforms.remove(name) else transforms[name] = transform
              table.repaint()
            }

            override fun getActionUpdateThread() = ActionUpdateThread.EDT
          })
        }
      },
      action("grid.group", null) { if (menuColumn >= 0) showGroups(menuColumn) },
      action("grid.json.expand", null) { if (menuColumn >= 0) expandJson(menuColumn) },
      action("grid.columns", AllIcons.Actions.Show) { manageColumns() },
    )
    PopupHandler.installPopupMenu(header, group, "ReStudioDataGridHeader")
  }

  // The columns.

  private fun hideColumn(name: String) {
    hiddenColumns += name
    applyHiddenColumns()
  }

  /** Removes the hidden columns from the column model, and adds back the columns that are not hidden. */
  private fun applyHiddenColumns() {
    val names = columnNames()
    val hide = hiddenColumns.toMutableSet()
    if (hideEmpty && model.rowCount > 0) {
      names.forEachIndexed { i, name -> if ((0 until model.rowCount).all { model.valueOrNull(it, i) == null }) hide += name }
    }
    val columnModel = table.columnModel
    val shown = (0 until columnModel.columnCount).map { columnModel.getColumn(it) }
    shown.filter { names.getOrNull(it.modelIndex) in hide }.forEach(columnModel::removeColumn)
    val present = (0 until columnModel.columnCount).map { columnModel.getColumn(it).modelIndex }.toSet()
    names.forEachIndexed { i, name ->
      if (name !in hide && i !in present) {
        columnModel.addColumn(TableColumn(i).apply { headerValue = name })
        // A column that comes back goes to its model place, after the shown columns before it.
        val target = (0 until columnModel.columnCount).count { columnModel.getColumn(it).modelIndex < i }
        columnModel.moveColumn(columnModel.columnCount - 1, target)
      }
    }
  }

  fun manageColumns() {
    val dialog = ColumnsDialog(project, columnNames(), hiddenColumns)
    if (!dialog.showAndGet()) return
    hiddenColumns.clear()
    hiddenColumns += dialog.hiddenColumns
    applyHiddenColumns()
  }

  /** Hides or shows the columns where all shown rows are null. */
  fun setHideEmptyColumns(hide: Boolean) {
    hideEmpty = hide
    applyHiddenColumns()
  }

  /** The names of the columns that the table shows, in their order. */
  val visibleColumns: List<String>
    get() = (0 until table.columnModel.columnCount).map { model.getColumnName(table.columnModel.getColumn(it).modelIndex) }

  fun showStatistics(column: Int) {
    val values = shownRows().map { it[column] }
    val stats = Aggregates.of(values)
    val text = DataBundle.message("grid.statistics.text", stats.count, stats.nulls, stats.distinct, stats.min ?: "-", stats.max ?: "-",
                                  stats.sum ?: "-", stats.avg ?: "-")
    Messages.showInfoMessage(project, text, DataBundle.message("grid.statistics.title", model.getColumnName(column)))
  }

  // The colors.

  private fun rowColor(row: Int): Color? {
    if (colorRules.isEmpty()) return null
    val columns = columnNames()
    val values = columns.indices.map { model.valueOrNull(row, it) }
    return colorRules.lastOrNull { it.matches(columns, values) }?.let { JBColor(Color(it.rgb), Color(it.rgb).darker().darker()) }
  }

  fun addColorRule() {
    val focus = focusCell()
    val dialog = ColorRuleDialog(project, columnNames(), focus?.let { model.getColumnName(it.second) }, focus?.let { model.valueOrNull(it.first, it.second) })
    if (!dialog.showAndGet()) return
    colorRules += dialog.rule
    table.repaint()
  }

  // The row tools.

  /** Adds a copy of each selected row as a new row. The key columns get their default, so the database gives new keys. */
  fun cloneRows(): List<Int> {
    if (!model.canInsert) return emptyList()
    val keys = model.table?.editTarget?.keyColumns.orEmpty().toSet()
    val names = columnNames()
    val rows = history.batch {
      selectedModelRows().map { row -> model.addRow(names.indices.filter { names[it] !in keys }.associateWith { model.valueOrNull(row, it) }) }
    }
    return rows.also(::selectModelRows)
  }

  /**
   * Adds the tab-separated rows of the clipboard as new rows, from the focused column on. The cells go to the shown
   * columns in their order, as the grid copies them. A header line is skipped.
   */
  fun pasteRows(text: String? = CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor)): List<Int> {
    if (!model.canInsert || text.isNullOrEmpty()) return emptyList()
    val names = columnNames()
    val first = table.selectedColumn.coerceAtLeast(0)
    val columns = (first until table.columnCount).map(table::convertColumnIndexToModel)
    val lines = GridImport.tabbed(text).let { rows -> if (rows.firstOrNull()?.map { it.orEmpty() }?.all { it in names } == true) rows.drop(1) else rows }
    val rows = history.batch {
      lines.map { cells ->
        // The grid copies a null and a default as their marker texts.
        model.addRow(columns.zip(cells).filter { it.second != ResultTableModel.DEFAULT }.associate { (column, cell) -> column to cell.takeIf { it != ResultTableModel.NULL } })
      }
    }
    return rows.also(::selectModelRows)
  }

  private fun selectModelRows(rows: List<Int>) {
    val view = rows.map(table::convertRowIndexToView).filter { it >= 0 }
    if (view.isEmpty()) return
    table.clearSelection()
    view.forEach { table.addRowSelectionInterval(it, it) }
    table.setColumnSelectionInterval(0, (table.columnCount - 1).coerceAtLeast(0))
    table.scrollRectToVisible(table.getCellRect(view.last(), 0, true))
  }

  /** Sets [value] in each selected cell that can change. */
  fun setSelected(value: (String?) -> String?) {
    if (table.isEditing) table.cellEditor.stopCellEditing()
    history.batch {
      for ((row, column) in selectedCells()) {
        if (model.isCellEditable(row, column)) model.setValueAt(value(model.valueOrNull(row, column)) ?: ResultTableModel.NULL, row, column)
      }
    }
  }

  // The SQL.

  private fun sqlWriter(): GridSql? {
    val style = style ?: return null
    val target = model.table?.editTarget
    val table = target?.handle?.get("qualified") ?: node?.let { style.name(it.name) } ?: return null
    return GridSql(style, table)
  }

  /** The SQL that a submit runs, as text. */
  fun previewText(): String? {
    if (table.isEditing) table.cellEditor.stopCellEditing()
    val sql = sqlWriter() ?: return null
    return sql.script(model.edits()).joinToString("\n")
  }

  /** The statements of [kind] for the selected rows. */
  fun generatedText(kind: GridSql.Kind): String? {
    val sql = sqlWriter() ?: return null
    val keys = model.table?.editTarget?.keyColumns.orEmpty()
    return sql.forRows(kind, selectedModelRows().map(::rowValues), keys).joinToString("\n")
  }

  // The foreign keys.

  /** The relation from the focused cell to another table, or null. */
  private fun outgoing(column: String): Relation? {
    val node = node ?: return null
    return relations.firstOrNull { it.from.path == node.path && column in it.fromColumns }
  }

  /** The relations from other tables to the table of the rows. */
  fun incoming(): List<Relation> {
    val node = node ?: return emptyList()
    return relations.filter { it.to.path == node.path }
  }

  /** Opens the referenced row of the focused foreign key cell in a data editor. Gives false without a relation. */
  fun openReferenced(): Boolean {
    val (row, column) = focusCell() ?: return false
    val relation = outgoing(model.getColumnName(column)) ?: return false
    val style = style ?: return false
    val values = rowValues(row)
    if (relation.fromColumns.any { it !in values }) return false
    val where = relation.toColumns.zip(relation.fromColumns).joinToString(" AND ") { (to, from) -> style.equalTo(to, values[from]) }
    open(relation.to, where)
    return true
  }

  /** Lets the user pick a referencing table, then opens its rows that point to the focused row. */
  fun showReferencing() {
    val (row, _) = focusCell() ?: return
    val incoming = incoming()
    if (incoming.isEmpty()) return
    val chooser = JBPopupFactory.getInstance().createPopupChooserBuilder(incoming)
      .setTitle(DataBundle.message("grid.fk.referencing"))
      .setRenderer(javax.swing.DefaultListCellRenderer().let { base ->
        javax.swing.ListCellRenderer<Relation> { list, value, index, selected, focus ->
          base.getListCellRendererComponent(list, "${value.from.name} (${value.fromColumns.joinToString()})", index, selected, focus)
        }
      })
      .setItemChosenCallback { openReferencing(it, row) }
      .createPopup()
    chooser.showInBestPositionFor(com.intellij.ide.DataManager.getInstance().getDataContext(table))
  }

  /** Opens the rows of the table of [relation] that point to [row]. */
  fun openReferencing(relation: Relation, row: Int) {
    open(relation.from, referencingWhere(relation, row) ?: return)
  }

  /** The filter of the rows of the table of [relation] that point to [row], or null. */
  fun referencingWhere(relation: Relation, row: Int): String? {
    val style = style ?: return null
    if (row !in 0 until model.rowCount) return null
    val values = rowValues(row)
    if (relation.toColumns.any { it !in values }) return null
    return relation.fromColumns.zip(relation.toColumns).joinToString(" AND ") { (from, to) -> style.equalTo(from, values[to]) }
  }

  /** The model row of the focused cell, or -1. */
  val focusedRow: Int get() = focusCell()?.first ?: -1

  private fun open(target: DataNode, where: String) {
    val name = DataConnections.getInstance().find(connectionId)?.name ?: connectionId
    TableDataFile.open(project, connectionId, name, target, where)
  }

  /** Reads the rows of the referenced table and lets the user pick the value of the focused foreign key cell. */
  fun pickReferenced() {
    val (row, column) = focusCell() ?: return
    if (!model.isCellEditable(row, column)) return
    val relation = outgoing(model.getColumnName(column)) ?: return
    val toColumn = relation.toColumns[relation.fromColumns.indexOf(model.getColumnName(column))]
    sessions.scope.launch {
      val result = runCatching {
        sessions.use(connectionId) { session ->
          val query = session.pageQuery(relation.to, "", "", MAX_VALUES, 0) ?: return@use null
          session.execute(query) as? QueryResult.Table
        }
      }
      withContext(Dispatchers.EDT) {
        result.exceptionOrNull()?.let { return@withContext Messages.showErrorDialog(project, it.message, DataBundle.message("grid.fk.pick")) }
        val rows = result.getOrNull() ?: return@withContext
        val dialog = ReferencePickerDialog(project, DataBundle.message("grid.fk.pick.title", relation.to.name), rows.columns, rows.rows)
        if (!dialog.showAndGet()) return@withContext
        val picked = dialog.pickedRow ?: return@withContext
        model.setValueAt(picked[rows.columns.indexOf(toColumn)] ?: ResultTableModel.NULL, row, column)
      }
    }
  }

  /**
   * Adds a virtual foreign key from the focused column. The user types the referenced table and column as
   * `table.column`, in the schema of the rows.
   */
  fun addVirtualKey(text: String? = null) {
    val (_, column) = focusCell() ?: return
    val node = node ?: return
    val name = model.getColumnName(column)
    val target = text ?: Messages.showInputDialog(project, DataBundle.message("grid.fk.virtual.prompt", name), DataBundle.message("grid.fk.virtual"), null) ?: return
    val table = target.substringBeforeLast('.', "").trim()
    val referenced = target.substringAfterLast('.').trim()
    if (table.isEmpty() || referenced.isEmpty()) return
    val relation = Relation("virtual: ${node.name} -> $table", node, listOf(name), VirtualRelations.sibling(node, table), listOf(referenced), virtual = true)
    VirtualRelations.add(connectionId, relation)
    relations = relations + relation
  }

  fun removeVirtualKeys() {
    val node = node ?: return
    VirtualRelations.removeFrom(connectionId, node)
    relations = relations.filterNot { it.virtual && it.from.path == node.path }
  }

  /** The table can get a virtual key: the data editor shows it, and it has no key of its own. */
  private fun canSetKey(): Boolean =
    host.node != null && style != null && model.columnCount > 0 && (model.table?.editTarget == null || virtualKey().isNotEmpty())

  private fun virtualKey(): List<String> = host.node?.let { VirtualKeys.get(connectionId, it) }.orEmpty()

  /** Makes the columns of [text], separated by commas, the key of a table without a primary key, and reads the rows again. */
  fun setVirtualKey(text: String? = null) {
    val node = host.node ?: return
    val selected = virtualKey().ifEmpty { table.selectedColumns.map { model.getColumnName(table.convertColumnIndexToModel(it)) } }
    val input = text ?: Messages.showInputDialog(project, DataBundle.message("grid.key.virtual.prompt", node.name), DataBundle.message("grid.key.virtual"),
                                                 null, selected.joinToString(", "), null) ?: return
    val names = columnNames()
    val typed = input.split(',').map(String::trim).filter(String::isNotEmpty)
    val columns = typed.map { name -> names.firstOrNull { it == name } ?: names.firstOrNull { it.equals(name, ignoreCase = true) } }
    val unknown = typed.filterIndexed { i, _ -> columns[i] == null }
    if (unknown.isNotEmpty()) {
      return Messages.showErrorDialog(project, DataBundle.message("grid.key.virtual.unknown", unknown.joinToString(", ")), DataBundle.message("grid.key.virtual"))
    }
    if (columns.isEmpty()) return
    VirtualKeys.set(connectionId, node, columns.filterNotNull().distinct())
    host.reload()
  }

  fun removeVirtualKey() {
    VirtualKeys.set(connectionId, host.node ?: return, emptyList())
    host.reload()
  }

  // The tools.

  /** The shown rows in the order of the table, with the cells of all columns. */
  private fun shownRows(): List<List<String?>> =
    (0 until table.rowCount).map { view -> table.convertRowIndexToModel(view).let { row -> (0 until model.columnCount).map { model.valueOrNull(row, it) } } }

  /** Counts the shown rows for each value of [column], the most frequent value first. */
  fun groupCounts(column: Int): List<Pair<String?, Int>> =
    shownRows().groupingBy { it[column] }.eachCount().entries.sortedWith(compareByDescending<Map.Entry<String?, Int>> { it.value }.thenBy { it.key ?: "" })
      .map { it.key to it.value }

  fun showGroups(column: Int) {
    val name = model.getColumnName(column)
    val rows = groupCounts(column).map { (value, count) -> listOf(value, count.toString()) }
    ReferencePickerDialog(project, DataBundle.message("grid.group.title", name), listOf(name, DataBundle.message("grid.group.count")), rows).show()
  }

  /**
   * The JSON objects of [column] as columns: the key columns of the rows first, then one column for each JSON key.
   * A cell that is not a JSON object gives empty cells.
   */
  fun expandedJson(column: Int): Pair<List<String>, List<List<String?>>> {
    val keys = model.table?.editTarget?.keyColumns.orEmpty().map(columnNames()::indexOf).filter { it >= 0 && it != column }
    val objects = shownRows().map { row ->
      row to runCatching { com.google.gson.JsonParser.parseString(row[column] ?: "").asJsonObject }.getOrNull()
    }
    val fields = LinkedHashSet<String>()
    objects.forEach { (_, json) -> json?.keySet()?.let(fields::addAll) }
    val columns = keys.map(model::getColumnName) + fields
    val rows = objects.map { (row, json) ->
      keys.map { row[it] } + fields.map { field -> json?.get(field)?.let { if (it.isJsonPrimitive) it.asString else if (it.isJsonNull) null else it.toString() } }
    }
    return columns to rows
  }

  fun expandJson(column: Int) {
    val (columns, rows) = expandedJson(column)
    ReferencePickerDialog(project, DataBundle.message("grid.json.title", model.getColumnName(column)), columns, rows).show()
  }

  fun showChart() {
    ChartDialog(project, columnNames(), shownRows()).show()
  }

  /** Shows the geometries of the shown rows. The column with the focus comes first. */
  fun showMap() {
    val columns = columnNames()
    val rows = shownRows()
    if (MapData.sources(columns, rows).isEmpty()) {
      Messages.showInfoMessage(project, DataBundle.message("map.none"), DataBundle.message("map.title"))
      return
    }
    MapDialog(project, columns, rows, focusCell()?.second).show()
  }

  /** Adds [count] new rows of fake data. The column types come from the tree of the table. */
  fun generateFakeRows(count: Int? = null) {
    val node = node ?: return
    if (!model.canInsert) return
    val number = count ?: Messages.showInputDialog(project, DataBundle.message("grid.fake.prompt"), DataBundle.message("grid.fake"), null, "10", null)
      ?.trim()?.toIntOrNull()?.takeIf { it in 1..MAX_FAKE_ROWS } ?: return
    val keys = relations.filter { it.from.path == node.path }
    val keyIndexes = model.table?.editTarget?.keyColumns.orEmpty().toSet().let { names -> columnNames().indices.filter { model.getColumnName(it) in names } }
    val taken = (0 until model.rowCount).map { row -> keyIndexes.map { model.valueOrNull(row, it) } }.toSet()
    sessions.scope.launch {
      val result = runCatching {
        sessions.use(connectionId) { session ->
          val columns = dev.restudio.data.schema.SchemaObjects.columns(session, node).map {
            FakeData.Column(it.name, it.detail.orEmpty().substringBefore(" not null").lowercase(), it.kind == dev.restudio.data.api.NodeKind.KEY)
          }
          // A foreign key needs values that the referenced table has.
          val references = keys.mapNotNull { key ->
            val query = session.pageQuery(key.to, "", "", MAX_VALUES, 0) ?: return@mapNotNull null
            val table = session.execute(query) as? QueryResult.Table ?: return@mapNotNull null
            val indexes = key.toColumns.map(table.columns::indexOf)
            if (-1 in indexes) null else FakeData.Reference(key.fromColumns, table.rows.map { row -> indexes.map(row::get) })
          }
          FakeData().rows(columns, number, references, taken)
        }
      }
      withContext(Dispatchers.EDT) {
        result.exceptionOrNull()?.let { return@withContext Messages.showErrorDialog(project, it.message, DataBundle.message("grid.fake")) }
        val rows = result.getOrDefault(emptyList())
        val names = columnNames()
        val added = history.batch { rows.map { row -> model.addRow(row.filterKeys { it in names }.mapKeys { names.indexOf(it.key) }) } }
        selectModelRows(added)
      }
    }
  }

  /**
   * Compares the rows of the table with the rows of another table with the same key, and shows the script that makes
   * the other table equal to this one. Each table gives at most [MAX_COMPARE_ROWS] rows.
   */
  fun compareWith(other: String? = null, show: (String) -> Unit = { SqlTextDialog(project, DataBundle.message("grid.compare.title"), it).show() }) {
    val node = node ?: return
    val keys = model.table?.editTarget?.keyColumns ?: return
    val name = other ?: Messages.showInputDialog(project, DataBundle.message("grid.compare.prompt", node.name), DataBundle.message("grid.compare"), null)?.trim()
    if (name.isNullOrEmpty()) return
    val target = VirtualRelations.sibling(node, name)
    sessions.scope.launch {
      val result = runCatching {
        sessions.use(connectionId) { session ->
          fun read(table: DataNode) = session.execute(session.pageQuery(table, "", "", MAX_COMPARE_ROWS, 0) ?: error(DataBundle.message("data.editor.unsupported"))) as QueryResult.Table
          val source = read(node)
          val copy = read(target)
          val diff = TableDiff.compare(source.columns, source.rows, copy.columns, copy.rows, keys)
          val style = session.sqlStyle() ?: SqlStyle()
          val qualified = copy.editTarget?.handle?.get("qualified") ?: style.name(name)
          val script = TableDiff.syncScript(diff, GridSql(style, qualified), keys)
          DataBundle.message("grid.compare.summary", node.name, name, diff.same, diff.onlySource.size, diff.onlyTarget.size, diff.changed.size) +
          "\n" + script.joinToString("\n")
        }
      }
      withContext(Dispatchers.EDT) {
        result.onSuccess(show)
        result.onFailure { Messages.showErrorDialog(project, it.message ?: it.javaClass.simpleName, DataBundle.message("grid.compare")) }
      }
    }
  }

  /** Shows the focused cell as an image, or says that the value is not an image. */
  fun showImage() {
    val (row, column) = focusCell() ?: return
    val image = model.valueOrNull(row, column)?.let(ImageValues::image)
    if (image == null) Messages.showInfoMessage(project, DataBundle.message("grid.image.none"), DataBundle.message("grid.image"))
    else ImageDialog(project, image).show()
  }

  // The record view.

  fun showRecord() {
    val rows = (0 until table.rowCount).map(table::convertRowIndexToModel)
    if (rows.isEmpty()) return
    val start = table.selectedRow.coerceAtLeast(0)
    RecordDialog(project, model, rows, start).show()
  }

  // The actions.

  private fun action(key: String, icon: javax.swing.Icon?, enabled: () -> Boolean = { true }, run: () -> Unit): AnAction =
    object : DumbAwareAction(DataBundle.message(key), null, icon) {
      override fun getActionUpdateThread() = ActionUpdateThread.EDT
      override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = enabled()
      }

      override fun actionPerformed(e: AnActionEvent) = run()
    }

  private val undoAction = action("grid.undo", AllIcons.Actions.Undo, { history.canUndo }) { undo() }
  private val redoAction = action("grid.redo", AllIcons.Actions.Redo, { history.canRedo }) { history.redo() }
  private val gotoAction = action("grid.fk.goto", AllIcons.Actions.Forward, { focusCell()?.let { outgoing(model.getColumnName(it.second)) } != null }) {
    openReferenced()
  }

  private fun installShortcuts() {
    val manager = ActionManager.getInstance()
    manager.getAction(IdeActions.ACTION_UNDO)?.shortcutSet?.let { undoAction.registerCustomShortcutSet(it, table) }
    manager.getAction(IdeActions.ACTION_REDO)?.shortcutSet?.let { redoAction.registerCustomShortcutSet(it, table) }
    manager.getAction(IdeActions.ACTION_GOTO_DECLARATION)?.shortcutSet?.let { gotoAction.registerCustomShortcutSet(it, table) }
    cloneAction.withShortcut(DataShortcut.CLONE, table)
  }

  private val cloneAction = action("grid.clone", AllIcons.Actions.Copy, { model.canInsert && table.selectedRowCount > 0 && !table.isEditing }) { cloneRows() }

  /** The actions for the toolbar of the host. */
  fun toolbarActions(): List<AnAction> = toolbarActions(project, connectionId, { this }) { host.reload() }

  /** True while the empty columns are hidden. */
  val hidesEmptyColumns: Boolean get() = hideEmpty

  fun undo() {
    if (table.isEditing) table.cellEditor.cancelCellEditing()
    history.undo()
  }

  fun redo() = history.redo()

  fun clearColorRules() {
    colorRules.clear()
    table.repaint()
  }

  private fun cellMenu(): ActionGroup {
    val editable = { focusCell()?.let { model.isCellEditable(it.first, it.second) } == true }
    val filter = DefaultActionGroup(DataBundle.message("grid.filter"), true).apply {
      templatePresentation.icon = AllIcons.General.Filter
      for (comparison in listOf(Comparison.EQUAL, Comparison.NOT_EQUAL, Comparison.IS_NULL, Comparison.NOT_NULL)) {
        add(action(comparison.key, null, { focusCell() != null }) { filterByCell(comparison) })
      }
      add(Separator.getInstance())
      add(action("grid.filter.values", null, { focusCell() != null }) { focusCell()?.let { filterByValues(it.second) } })
      add(action("grid.filter.clear", null, { hasRowFilter }) { clearFilters() })
    }
    val macros = DefaultActionGroup(DataBundle.message("grid.macros"), true).apply {
      add(action("grid.macro.upper", null, editable) { setSelected { it?.uppercase() } })
      add(action("grid.macro.lower", null, editable) { setSelected { it?.lowercase() } })
      add(action("grid.macro.trim", null, editable) { setSelected { it?.trim() } })
      add(action("grid.macro.uuid", null, editable) { setSelected { UUID.randomUUID().toString() } })
      add(action("grid.macro.null", null, editable) { setSelected { null } })
    }
    val generate = DefaultActionGroup(DataBundle.message("grid.generate"), true).apply {
      for (kind in GridSql.Kind.entries) {
        add(object : DumbAwareAction(kind.name) {
          override fun getActionUpdateThread() = ActionUpdateThread.EDT
          override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = style != null && table.selectedRowCount > 0
          }

          override fun actionPerformed(e: AnActionEvent) {
            generatedText(kind)?.let { SqlTextDialog(project, DataBundle.message("grid.generate.title", kind.name), it).show() }
          }
        })
      }
    }
    return DefaultActionGroup(
      gotoAction,
      action("grid.fk.referencing", null, { focusCell() != null && incoming().isNotEmpty() }) { showReferencing() },
      action("grid.fk.pick", null, { editable() && focusCell()?.let { outgoing(model.getColumnName(it.second)) } != null }) { pickReferenced() },
      action("grid.fk.virtual", null, { node != null && focusCell() != null }) { addVirtualKey() },
      action("grid.fk.virtual.remove", null, { relations.any { it.virtual && it.from.path == node?.path } }) { removeVirtualKeys() },
      action("grid.key.virtual", null, ::canSetKey) { setVirtualKey() },
      action("grid.key.virtual.remove", null, { virtualKey().isNotEmpty() }) { removeVirtualKey() },
      Separator.getInstance(),
      filter,
      Separator.getInstance(),
      cloneAction,
      action("grid.paste.rows", AllIcons.Actions.MenuPaste, { model.canInsert }) { pasteRows() },
      action("grid.set.value", null, editable) {
        val text = Messages.showInputDialog(project, DataBundle.message("grid.set.value.prompt"), DataBundle.message("grid.set.value"), null)
        if (text != null) setSelected { text }
      },
      macros,
      Separator.getInstance(),
      generate,
      action("grid.record", null, { table.rowCount > 0 }) { showRecord() },
      action("grid.image", AllIcons.FileTypes.Image, { focusCell() != null }) { showImage() },
      action("grid.column.statistics", null, { focusCell() != null }) { focusCell()?.let { showStatistics(it.second) } },
      DefaultActionGroup(DataBundle.message("grid.tools"), true).apply {
        add(action("grid.group", null, { focusCell() != null }) { focusCell()?.let { showGroups(it.second) } })
        add(action("grid.json.expand", null, { focusCell() != null }) { focusCell()?.let { expandJson(it.second) } })
        add(action("grid.chart", null, { table.rowCount > 0 }) { showChart() })
        add(action("grid.map", null, { table.rowCount > 0 }) { showMap() })
        add(action("grid.fake", null, { model.canInsert && node != null }) { generateFakeRows() })
        add(action("grid.compare", null, { node != null && model.table?.editTarget != null }) { compareWith() })
      },
      Separator.getInstance(),
      undoAction,
      redoAction,
    )
  }

  // The init block comes after the actions, because it uses them.
  init {
    table.rowSorter = sorter
    // The rows are as high as the rows of DataGrip.
    // The font of the code editor, as in DataGrip. The digits of the numbers and the dates are then below each other.
    table.font = EditorFontType.getGlobalPlainFont()
    table.rowHeight = maxOf(JBUI.scale(ROW_HEIGHT), table.getFontMetrics(table.font).height + JBUI.scale(ROW_PADDING))
    (table.getDefaultRenderer(Any::class.java) as? ResultCellRenderer)?.let {
      it.rowColor = ::rowColor
      it.display = ::display
    }
    model.addTableModelListener { e ->
      // The table makes its columns again after this listener, so the hidden columns go away later.
      // The table and its sorter get the event after this listener, so the selection is up to date only later.
      if (e.firstRow == TableModelEvent.HEADER_ROW) SwingUtilities.invokeLater { resultChanged() }
      else SwingUtilities.invokeLater { updateAggregates() }
    }
    search.addDocumentListener(object : DocumentAdapter() {
      override fun textChanged(e: DocumentEvent) = applyRowFilter()
    })
    table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) updateAggregates() }
    table.columnModel.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) updateAggregates() }
    table.cellSelectionEnabled = true
    installShortcuts()
    PopupHandler.installPopupMenu(table, cellMenu(), "ReStudioDataGrid")
    installHeader()
  }

  /** The edits of the model as row edits. A shortcut for the hosts. */
  fun edits(): List<RowEdit> = model.edits()

  companion object {
    /** The width of one mark of the column header, and the space on the right of the marks. */
    private const val MARK_WIDTH = 16
    private const val MARK_PADDING = 6

    /** The height of a row of the result table, before the scale of the screen. */
    private const val ROW_HEIGHT = 26
    private const val ROW_PADDING = 6

    /**
     * The toolbar actions of a grid. They act on the grid that [current] gives, so the console can use one toolbar for
     * all its result tabs.
     */
    fun toolbarActions(project: Project, connectionId: String, current: () -> DataGrid?, reload: () -> Unit): List<AnAction> {
      fun act(key: String, icon: javax.swing.Icon?, enabled: (DataGrid) -> Boolean = { true }, run: (DataGrid) -> Unit): AnAction =
        object : DumbAwareAction(DataBundle.message(key), null, icon) {
          override fun getActionUpdateThread() = ActionUpdateThread.EDT
          override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = current()?.let(enabled) == true
          }

          override fun actionPerformed(e: AnActionEvent) {
            current()?.let(run)
          }
        }
      val view = DefaultActionGroup(DataBundle.message("grid.view"), true).apply {
        templatePresentation.icon = AllIcons.Actions.Show
        add(act("grid.record", null, { it.table.rowCount > 0 }) { it.showRecord() })
        add(act("grid.columns", null, { it.model.columnCount > 0 }) { it.manageColumns() })
        add(object : ToggleAction(DataBundle.message("grid.columns.hide.empty")), DumbAware {
          override fun isSelected(e: AnActionEvent) = current()?.hidesEmptyColumns == true
          override fun setSelected(e: AnActionEvent, state: Boolean) {
            current()?.setHideEmptyColumns(state)
          }

          override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        add(Separator.getInstance())
        add(act("grid.color.add", null, { it.model.columnCount > 0 }) { it.addColorRule() })
        add(act("grid.color.clear", null, { it.colorRules.isNotEmpty() }) { it.clearColorRules() })
        add(act("grid.filter.clear", null, { it.hasRowFilter }) { it.clearFilters() })
        add(Separator.getInstance())
        add(act("grid.chart", null, { it.table.rowCount > 0 }) { it.showChart() })
        add(act("grid.map", null, { it.table.rowCount > 0 }) { it.showMap() })
        add(act("grid.fake", null, { it.model.canInsert && it.node != null }) { it.generateFakeRows() })
        add(act("grid.compare", null, { it.node != null && it.model.table?.editTarget != null }) { it.compareWith() })
      }
      return listOf(
        act("grid.undo", AllIcons.Actions.Undo, { it.history.canUndo }) { it.undo() },
        act("grid.redo", AllIcons.Actions.Redo, { it.history.canRedo }) { it.redo() },
        act("grid.preview", AllIcons.Actions.Preview, { it.model.hasChanges && it.style != null }) { grid ->
          grid.previewText()?.let { SqlTextDialog(project, DataBundle.message("grid.preview.title"), it).show() }
        },
        Separator.getInstance(),
        *TransactionActions.create(project, connectionId, reload).toTypedArray(),
        Separator.getInstance(),
        view,
      )
    }

    /** The most values of a filter list and the most rows of the foreign key picker. */
    const val MAX_VALUES = 500

    /** The most distinct values of a relation hint query. */
    private const val MAX_HINTS = 200
    private const val MAX_FAKE_ROWS = 1000
    private const val MAX_COMPARE_ROWS = 10_000

    /** Null first, then numbers by value when both cells are numbers, else texts. */
    val CELL_ORDER: Comparator<Any?> = Comparator { a, b ->
      val x = (a as? String)?.takeIf { it != ResultTableModel.NULL }
      val y = (b as? String)?.takeIf { it != ResultTableModel.NULL }
      when {
        x == null && y == null -> 0
        x == null -> -1
        y == null -> 1
        else -> {
          val m = x.toBigDecimalOrNull()
          val n = y.toBigDecimalOrNull()
          if (m != null && n != null) m.compareTo(n) else x.compareTo(y, ignoreCase = true)
        }
      }
    }
  }
}
