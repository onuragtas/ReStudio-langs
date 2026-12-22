package dev.restudio.data.logs.ui

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.util.Disposer
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.logs.FieldValues
import dev.restudio.data.logs.LogContext
import dev.restudio.data.logs.LogField
import dev.restudio.data.logs.LogFields
import dev.restudio.data.logs.LogFilter
import dev.restudio.data.logs.LogPage
import dev.restudio.data.logs.LogQuery
import dev.restudio.data.logs.LogRecord
import dev.restudio.data.logs.LogSession
import dev.restudio.data.logs.LogSource
import dev.restudio.data.logs.LogStream
import dev.restudio.data.logs.QueryLanguage
import dev.restudio.data.logs.TimeRange
import dev.restudio.data.model.DataSessions
import dev.restudio.data.ui.SourceEditor
import dev.restudio.data.ui.SourceFile
import dev.restudio.data.ui.TextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.JComponent
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.KeyStroke
import javax.swing.Timer
import javax.swing.table.DefaultTableModel

/**
 * The log view of one stream: a Kibana data view or saved search, a Graylog stream, or an Elasticsearch index pattern.
 * It has the query bar, the time range, the histogram, the filters, the field list, the table and the detail of the
 * selected record. The layout of the stream stays in [LogViewSettings].
 */
class LogViewEditor(project: Project, file: SourceFile) : SourceEditor(project, file), LogLook, LogFieldHost {
  private val settings = LogViewSettings.getInstance()
  private val streamId = file.node?.path?.get(STREAM).orEmpty()
  private var stream = LogStream(streamId, file.node?.name ?: streamId, LogStream.Kind.INDEX, streamId)
  private var layout = settings.layout(file.connectionId, streamId) ?: LogLayout()
  private var fields: List<LogField> = emptyList()

  /** The filters of a Kibana saved search. The first open of the search uses them. */
  @Volatile
  private var savedFilters: List<LogFilter> = emptyList()
  private var languages: List<QueryLanguage> = QueryLanguage.entries
  private var range: TimeRange = TimeRange.Relative(layout.rangeSeconds)
  private var ascending = false
  private var page: LogPage? = null
  private var lastQuery: LogQuery? = null
  private var loading = false
  private var generation = 0
  private var job: Job? = null
  private var refreshSeconds = 0
  private var live = false
  private val refreshTimer = Timer(1000) { if (!loading) search(keepSelection = true) }.apply { isRepeats = true }
  private val liveTimer = Timer(LIVE_MILLIS) { tail() }.apply { isRepeats = true }

  private val queryField = LogQueryField(project, { fields.map { it.name } }) { field -> blockingValues(field) }
  private val language = ComboBox<QueryLanguage>().apply { getAccessibleContext().accessibleName = DataBundle.message("logs.language.name") }
  private val rangeLink = ActionLink("") { rangePopup(it.source as JComponent) }.apply { setDropDownLinkIcon() }
  private val filterBar = LogFilterBar(project, { fields.map { it.name } }) { filters -> saveLayout { it.copy(filters = filters) }; search() }
  private val histogram = LogHistogramPanel { from, to -> setRange(TimeRange.Absolute(from, to)) }
  private val model = LogTableModel()
  private val tables = LogTables(model, this)
  private val fieldList = LogFieldList(this)
  private val status = JBLabel().apply { foreground = UIUtil.getContextHelpForeground(); border = JBUI.Borders.empty(2, 8) }
  private val detailModel = object : DefaultTableModel(arrayOf<Any>(DataBundle.message("logs.detail.field"), DataBundle.message("logs.detail.value")), 0) {
    override fun isCellEditable(row: Int, column: Int) = false
  }
  private val detailTable = DetailTable(detailModel).apply { setShowGrid(false); getAccessibleContext().accessibleName = DataBundle.message("logs.detail.name") }
  private val detailJson = TextView(project, this)
  private val detailText = LogLinks.console(project).also { Disposer.register(this, it) }
  private val detail = JBTabbedPane().apply {
    addTab(DataBundle.message("logs.detail.table"), ScrollPaneFactory.createScrollPane(detailTable, true))
    addTab(DataBundle.message("logs.detail.text"), detailText.component)
    addTab(DataBundle.message("logs.detail.json"), detailJson)
  }
  private val patterns = LogPatternView({ messageField }, { model.records }) { query -> queryField.text = query; search() }
  private val centerTabs = JBTabbedPane()
  private val tableSplit = OnePixelSplitter(false, "restudio.logs.detail", 0.68f)
  private val sideSplit = OnePixelSplitter(false, "restudio.logs.fields", 0.18f)
  private val top = JPanel(BorderLayout())

  /** The scroll pane of the table. [build] sets it. */
  private var tableScroll: javax.swing.JScrollPane? = null

  override val timeField: String get() = stream.timeField
  override val levelField: String? get() = layout.levelField.ifEmpty { null } ?: LogFields.first(LogFields.LEVEL, fields.map { it.name })
  override val wrap: Boolean get() = layout.wrap
  override val levelColors: Boolean get() = layout.levelColors
  override val maxCellText: Int get() = layout.maxCellText
  override var highlights: List<String> = emptyList()
    private set

  init {
    build()
    loadStream()
  }

  private fun build() {
    val queryRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
      border = JBUI.Borders.empty(4, 6)
      add(language, BorderLayout.WEST)
      add(queryField.component, BorderLayout.CENTER)
      add(JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply { add(rangeLink); add(toolbar(searchActions())) }, BorderLayout.EAST)
    }
    language.addActionListener {
      val selected = language.selectedItem as? QueryLanguage ?: return@addActionListener
      queryField.setLanguage(selected)
      if (selected != layout.language) saveLayout { it.copy(language = selected) }
    }
    object : DumbAwareAction() {
      override fun getActionUpdateThread() = ActionUpdateThread.EDT
      override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = !queryField.completing
      }

      override fun actionPerformed(e: AnActionEvent) = search()
    }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)), queryField.component)

    top.add(queryRow, BorderLayout.NORTH)
    top.add(JPanel(BorderLayout()).apply {
      add(filterBar, BorderLayout.CENTER)
      add(toolbar(viewActions()), BorderLayout.EAST)
    }, BorderLayout.CENTER)
    top.add(histogram, BorderLayout.SOUTH)

    val tableScroll = ScrollPaneFactory.createScrollPane(tables.main, true)
    this.tableScroll = tableScroll
    tableScroll.verticalScrollBar.model.addChangeListener { maybeLoadMore() }
    tables.main.emptyText.text = DataBundle.message("logs.table.empty")
    tables.main.accessibleContext.accessibleName = DataBundle.message("logs.table.name")
    for (table in listOf(tables.main, tables.pinned)) {
      table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showDetail() }
      table.tableHeader.addMouseListener(headerMouse(table))
      table.addMouseListener(rowMouse(table))
      table.columnModel.addColumnModelListener(object : javax.swing.event.TableColumnModelListener {
        override fun columnMoved(e: javax.swing.event.TableColumnModelEvent) {
          if (e.fromIndex != e.toIndex) saveColumns()
        }

        override fun columnMarginChanged(e: javax.swing.event.ChangeEvent) = Unit
        override fun columnAdded(e: javax.swing.event.TableColumnModelEvent) = Unit
        override fun columnRemoved(e: javax.swing.event.TableColumnModelEvent) = Unit
        override fun columnSelectionChanged(e: javax.swing.event.ListSelectionEvent) = Unit
      })
      table.tableHeader.addMouseListener(object : MouseAdapter() {
        override fun mouseReleased(e: MouseEvent) = saveColumns()
      })
    }
    object : DumbAwareAction() {
      override fun actionPerformed(e: AnActionEvent) = copySelected()
    }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_C, java.awt.Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx)), tables.main)
    detailTable.addMouseListener(detailMouse())

    centerTabs.addTab(DataBundle.message("logs.tab.records"), tableScroll)
    centerTabs.addTab(DataBundle.message("logs.tab.patterns"), patterns)
    centerTabs.addChangeListener { if (centerTabs.selectedComponent === patterns) patterns.refresh() }
    val center = JPanel(BorderLayout()).apply {
      add(centerTabs, BorderLayout.CENTER)
      add(status, BorderLayout.SOUTH)
    }
    tableSplit.firstComponent = center
    tableSplit.secondComponent = detail.takeIf { layout.detail }
    sideSplit.firstComponent = fieldList.takeIf { layout.fieldList }
    sideSplit.secondComponent = tableSplit
    histogram.isVisible = layout.histogram
    content.add(top, BorderLayout.NORTH)
    content.add(sideSplit, BorderLayout.CENTER)
    updateRangeText()
  }

  private fun toolbar(actions: List<AnAction>): JComponent =
    com.intellij.openapi.actionSystem.ActionManager.getInstance().createActionToolbar("ReStudioLogs", DefaultActionGroup(actions), true).let { toolbar ->
      toolbar.targetComponent = content
      toolbar.layoutStrategy = com.intellij.openapi.actionSystem.toolbarLayout.ToolbarLayoutStrategy.NOWRAP_STRATEGY
      toolbar.component.apply { isOpaque = false; border = JBUI.Borders.empty() }
    }

  // ---- The stream and the fields ----

  /** Reads the stream, its fields and its languages, then sets the columns and runs the first search. */
  private fun loadStream() {
    status.text = DataBundle.message("logs.loading")
    background({ session ->
      val logs = logsOf(session)
      val found = logs.streams().firstOrNull { it.id == streamId } ?: stream
      savedFilters = (logs as? dev.restudio.data.kibana.KibanaLogs)?.savedFilters(found).orEmpty()
      // Without the field list the view still shows the records. The search then gives the fields.
      val fieldsOf = runCatching { logs.fields(found) }.getOrElse { e ->
        if (e is kotlinx.coroutines.CancellationException) throw e
        com.intellij.openapi.diagnostic.Logger.getInstance(LogViewEditor::class.java).warn("The field list of the log stream failed", e)
        emptyList()
      }
      Triple(found, fieldsOf, logs.languages)
    }, failed = { e -> status.text = e.message ?: e.javaClass.simpleName; status.foreground = com.intellij.ui.JBColor.RED }) { (found, fieldsOf, languagesOf) ->
      fields = fieldsOf
      val names = fieldsOf.map { it.name }.toSet()
      // An index without the default time field uses its first date field.
      stream = if (found.timeField in names || names.isEmpty()) found
               else fieldsOf.firstOrNull { it.type.startsWith("date") }?.let { found.copy(timeField = it.name) } ?: found
      languages = languagesOf
      language.model = javax.swing.DefaultComboBoxModel(languagesOf.toTypedArray())
      val preferred = layout.language?.takeIf { it in languagesOf } ?: stream.savedLanguage?.takeIf { it in languagesOf } ?: languagesOf.first()
      language.selectedItem = preferred
      queryField.setLanguage(preferred)
      if (layout.columns.isEmpty()) layout = layout.copy(columns = defaultColumns(names))
      if (layout.query.isEmpty() && layout.filters.isEmpty()) layout = layout.copy(query = stream.savedQuery, filters = savedFilters)
      queryField.text = layout.query
      filterBar.setFilters(layout.filters)
      applyColumns()
      fieldList.setFields(fieldsOf)
      search()
    }
  }

  private fun defaultColumns(names: Set<String>): List<LogColumn> {
    val saved = stream.savedColumns.filter { it in names }
    if (saved.isNotEmpty()) return listOf(LogColumn(stream.timeField)) + saved.map { LogColumn(it) }
    val level = LogFields.first(LogFields.LEVEL, names)
    val message = LogFields.first(LogFields.MESSAGE, names)
    return listOfNotNull(LogColumn(stream.timeField), level?.let { LogColumn(it, format = ColumnFormat.LEVEL) },
                         LogColumn(message ?: LogCells.SOURCE))
  }

  /**
   * Takes the fields from [records] when the source gave no field list. The default columns change to the message
   * column of these fields. Columns that the user chose stay.
   */
  private fun useRecordFields(records: List<LogRecord>) {
    val names = LogFields.recordFields(records)
    if (names.isEmpty()) return
    val defaults = defaultColumns(emptySet())
    fields = names.map { LogField(it, "unknown", true) }
    if (layout.columns.isEmpty() || layout.columns == defaults) {
      saveLayout { it.copy(columns = defaultColumns(names.toSet())) }
      applyColumns()
    }
    fieldList.setFields(fields)
  }

  private fun logsOf(session: dev.restudio.data.api.DataSession): LogSource =
    (session as? LogSession)?.logs ?: error(DataBundle.message("logs.error.unsupported"))

  // ---- The search ----

  private fun query(after: dev.restudio.data.logs.LogCursor? = null, size: Int = PAGE): LogQuery =
    LogQuery(stream, queryField.text.trim(), language.selectedItem as? QueryLanguage ?: languages.first(), range, filterBar.filters,
             size = size, after = after, ascending = ascending)

  /** Runs the search and the histogram again from the first page. */
  fun search(keepSelection: Boolean = false) {
    val query = query()
    lastQuery = query
    val selectedId = if (keepSelection) selectedRecords().firstOrNull()?.id else null
    saveLayout { it.copy(query = query.text, filters = query.filters) }
    settings.addHistory(file.connectionId, query.text)
    highlights = LogCells.highlightTerms(query.text)
    updateRangeText()
    val id = ++generation
    job?.cancel()
    loading = true
    histogram.loading = true
    histogram.range = query.resolved
    status.foreground = UIUtil.getContextHelpForeground()
    status.text = DataBundle.message("logs.searching")
    val level = levelField
    job = sessions.scope.launch {
      val result = runCatching {
        sessions.use(file.connectionId) { session ->
          val logs = logsOf(session)
          logs.search(query) to runCatching { logs.histogram(query, histogramBuckets(), level) }
        }
      }
      withContext(Dispatchers.EDT) {
        if (id != generation) return@withContext
        loading = false
        histogram.loading = false
        result.onSuccess { (found, bars) ->
          page = found
          if (fields.isEmpty() && found.records.isNotEmpty()) useRecordFields(found.records)
          model.setRecords(found.records)
          tables.updateRowHeights(layout.wrap, layout.density)
          histogram.histogram = bars.getOrNull()
          histogram.error = bars.exceptionOrNull()?.let { e -> e.message ?: e.javaClass.simpleName }
          showStatus()
          if (centerTabs.selectedComponent === patterns) patterns.refresh()
          val index = selectedId?.let { wanted -> found.records.indexOfFirst { it.id == wanted } } ?: -1
          if (index >= 0) tables.main.selectionModel.setSelectionInterval(index, index)
          else if (found.records.isNotEmpty() && !keepSelection) tables.main.selectionModel.setSelectionInterval(0, 0)
        }
        result.onFailure { e -> showFailure(e) }
      }
    }
  }

  private fun histogramBuckets(): Int = (histogram.width / JBUI.scale(8)).coerceIn(20, 120)

  /** Loads the next page when the table shows its last rows. */
  private fun maybeLoadMore() {
    val current = page ?: return
    val next = current.next ?: return
    if (loading || model.rowCount == 0) return
    val visible = tables.main.visibleRect
    val lastRow = tables.main.rowAtPoint(java.awt.Point(0, visible.y + visible.height))
    if (lastRow != -1 && lastRow < model.rowCount - LOAD_AHEAD) return
    val query = (lastQuery ?: return).copy(after = next)
    val id = generation
    loading = true
    status.text = DataBundle.message("logs.loading.more")
    job = sessions.scope.launch {
      val result = runCatching { sessions.use(file.connectionId) { logsOf(it).search(query) } }
      withContext(Dispatchers.EDT) {
        if (id != generation) return@withContext
        loading = false
        result.onSuccess { more ->
          val known = model.records.mapTo(HashSet()) { it.id }
          model.append(more.records.filter { it.id !in known })
          page = more.copy(total = more.total ?: current.total, records = model.records)
          tables.updateRowHeights(layout.wrap, layout.density)
          showStatus()
        }
        result.onFailure { e -> showFailure(e) }
      }
    }
  }

  /** The live view: adds the records that came after the newest record. */
  private fun tail() {
    if (loading || ascending) return
    val newest = model.records.firstOrNull()?.time ?: Instant.now().minusSeconds(60)
    val query = query(size = LIVE_PAGE).copy(range = TimeRange.Absolute(newest, Instant.now().plusSeconds(1)))
    val resolved = query.copy(resolved = query.range.resolve())
    val id = generation
    sessions.scope.launch {
      val result = runCatching { sessions.use(file.connectionId) { logsOf(it).search(resolved) } }
      withContext(Dispatchers.EDT) {
        if (id != generation || !live) return@withContext
        result.onSuccess { found ->
          val known = model.records.mapTo(HashSet()) { it.id }
          val fresh = found.records.filter { it.id !in known }
          if (fresh.isEmpty()) return@onSuccess
          val selected = selectedRecords().firstOrNull()?.id
          model.prepend(fresh, MAX_LIVE)
          page = page?.copy(records = model.records, total = page?.total?.plus(fresh.size))
          tables.updateRowHeights(layout.wrap, layout.density)
          selected?.let { wanted -> model.records.indexOfFirst { it.id == wanted }.takeIf { it >= 0 }?.let { tables.main.selectionModel.setSelectionInterval(it, it) } }
          showStatus()
        }
      }
    }
  }

  private fun cancel() {
    generation++
    job?.cancel()
    loading = false
    histogram.loading = false
    sessions.scope.launch { runCatching { sessions.use(file.connectionId) { logsOf(it).cancel() } } }
    status.text = DataBundle.message("logs.cancelled")
  }

  private fun showStatus() {
    val current = page ?: return
    val total = current.total?.let { "%,d".format(it) + if (current.totalIsLowerBound) "+" else "" } ?: "?"
    val order = DataBundle.message(if (ascending) "logs.order.oldest" else "logs.order.newest")
    status.text = DataBundle.message("logs.status", "%,d".format(model.rowCount), total, current.millis, order) +
                  (if (live) "  ·  " + DataBundle.message("logs.live.on") else "")
  }

  private fun showFailure(e: Throwable) {
    if (e is kotlinx.coroutines.CancellationException) return
    status.foreground = com.intellij.ui.JBColor.RED
    status.text = (e.message ?: e.javaClass.simpleName).lineSequence().first().take(300)
    status.toolTipText = e.message
  }

  // ---- The time range ----

  private fun setRange(value: TimeRange) {
    range = value
    if (value is TimeRange.Relative) saveLayout { it.copy(rangeSeconds = value.seconds) }
    search()
  }

  private fun updateRangeText() {
    rangeLink.text = when (val current = range) {
      is TimeRange.Relative -> DataBundle.message("logs.range.last", TimeRange.shortName(current.seconds))
      is TimeRange.Absolute -> "${RANGE_FORMAT.format(current.from.atZone(ZoneId.systemDefault()))} → ${RANGE_FORMAT.format(current.to.atZone(ZoneId.systemDefault()))}"
    }
  }

  private fun rangePopup(anchor: JComponent) {
    val custom = DataBundle.message("logs.range.custom")
    val items = TimeRange.PRESETS.map { DataBundle.message("logs.range.last", TimeRange.shortName(it.seconds)) } + custom
    val step = object : BaseListPopupStep<String>(DataBundle.message("logs.range.title"), items) {
      override fun onChosen(selectedValue: String, finalChoice: Boolean): PopupStep<*>? {
        doFinalStep {
          val index = items.indexOf(selectedValue)
          if (index in TimeRange.PRESETS.indices) setRange(TimeRange.PRESETS[index])
          else RangeDialog(project, range).takeIf { it.showAndGet() }?.range()?.let(::setRange)
        }
        return FINAL_CHOICE
      }
    }
    JBPopupFactory.getInstance().createListPopup(step).showUnderneathOf(anchor)
  }

  /** The dialog of an absolute or a relative range. Each field takes `now-15m`, an ISO time or a local date and time. */
  private class RangeDialog(project: Project, old: TimeRange) : DialogWrapper(project) {
    private val now = Instant.now()
    private val from = JBTextField(30)
    private val to = JBTextField(30)

    init {
      title = DataBundle.message("logs.range.custom")
      when (old) {
        is TimeRange.Relative -> { from.text = "now-${TimeRange.shortName(old.seconds)}"; to.text = "now" }
        is TimeRange.Absolute -> { from.text = old.from.toString(); to.text = old.to.toString() }
      }
      init()
    }

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
      .addLabeledComponent(DataBundle.message("logs.range.from"), from)
      .addLabeledComponent(DataBundle.message("logs.range.to"), to)
      .addComponent(JBLabel(DataBundle.message("logs.range.hint")).apply { foreground = UIUtil.getContextHelpForeground() })
      .panel

    override fun doValidate(): com.intellij.openapi.ui.ValidationInfo? {
      val start = TimeRange.parseTime(from.text, now) ?: return com.intellij.openapi.ui.ValidationInfo(DataBundle.message("logs.range.wrong"), from)
      val end = TimeRange.parseTime(to.text, now) ?: return com.intellij.openapi.ui.ValidationInfo(DataBundle.message("logs.range.wrong"), to)
      return if (!start.isBefore(end)) com.intellij.openapi.ui.ValidationInfo(DataBundle.message("logs.range.order"), to) else null
    }

    fun range(): TimeRange {
      val relative = Regex("""\s*now\s*-\s*(\d+)([smhdw])\s*""").matchEntire(from.text)
      if (relative != null && to.text.trim() == "now") {
        val seconds = relative.groupValues[1].toLong() * when (relative.groupValues[2]) { "s" -> 1L; "m" -> 60L; "h" -> 3600L; "d" -> 86400L; else -> 604800L }
        return TimeRange.Relative(seconds)
      }
      return TimeRange.Absolute(TimeRange.parseTime(from.text, now)!!, TimeRange.parseTime(to.text, now)!!)
    }
  }

  // ---- The columns ----

  private fun applyColumns() {
    model.setColumns(layout.columns)
    tables.applyColumns(layout.columns)
    // The pinned columns are the row header of the scroll pane. Without them the header takes no width.
    tableScroll?.let { scroll ->
      if (layout.columns.any { it.pinned }) {
        scroll.setRowHeaderView(tables.pinned)
        scroll.rowHeader.preferredSize = tables.pinned.preferredScrollableViewportSize
        scroll.setCorner(javax.swing.ScrollPaneConstants.UPPER_LEFT_CORNER, tables.pinned.tableHeader)
      }
      else {
        scroll.setRowHeaderView(null)
        scroll.setCorner(javax.swing.ScrollPaneConstants.UPPER_LEFT_CORNER, null)
      }
    }
    tables.updateRowHeights(layout.wrap, layout.density)
    fieldList.refill()
    content.revalidate()
  }

  private fun saveColumns() {
    val current = tables.currentColumns()
    if (current.size == layout.columns.size && current != layout.columns) saveLayout { it.copy(columns = current) }
  }

  override fun isColumn(field: String) = layout.columns.any { it.field == field }

  override fun toggleColumn(field: String) {
    val columns = tables.currentColumns().ifEmpty { layout.columns }
    saveLayout { it.copy(columns = if (columns.any { column -> column.field == field }) columns.filterNot { column -> column.field == field } else columns + LogColumn(field)) }
    applyColumns()
  }

  private fun changeColumn(field: String, change: (LogColumn) -> LogColumn) {
    val columns = tables.currentColumns().ifEmpty { layout.columns }
    saveLayout { it.copy(columns = columns.map { column -> if (column.field == field) change(column) else column }) }
    applyColumns()
  }

  private fun moveColumn(field: String, by: Int) {
    val columns = tables.currentColumns().ifEmpty { layout.columns }.toMutableList()
    val index = columns.indexOfFirst { it.field == field }
    val target = (index + by).coerceIn(0, columns.size - 1)
    if (index < 0 || target == index) return
    columns.add(target, columns.removeAt(index))
    saveLayout { it.copy(columns = columns) }
    applyColumns()
  }

  private fun headerMouse(table: JBTable) = object : MouseAdapter() {
    override fun mousePressed(e: MouseEvent) = popup(e)
    override fun mouseReleased(e: MouseEvent) = popup(e)

    override fun mouseClicked(e: MouseEvent) {
      if (e.button != MouseEvent.BUTTON1 || e.clickCount != 1) return
      val column = table.columnAtPoint(e.point).takeIf { it >= 0 } ?: return
      if (model.columns[table.convertColumnIndexToModel(column)].field == stream.timeField) {
        ascending = !ascending
        search()
      }
    }

    private fun popup(e: MouseEvent) {
      if (!e.isPopupTrigger) return
      val column = table.columnAtPoint(e.point).takeIf { it >= 0 } ?: return
      val spec = model.columns[table.convertColumnIndexToModel(column)]
      columnMenu(spec).show(e.component, e.x, e.y)
    }
  }

  private fun columnMenu(spec: LogColumn): JPopupMenu = JPopupMenu().apply {
    add(item("logs.column.remove") { toggleColumn(spec.field) })
    add(item(if (spec.pinned) "logs.column.unpin" else "logs.column.pin") { changeColumn(spec.field) { it.copy(pinned = !it.pinned) } })
    add(item("logs.column.left") { moveColumn(spec.field, -1) })
    add(item("logs.column.right") { moveColumn(spec.field, 1) })
    add(JMenu(DataBundle.message("logs.column.format")).apply {
      ColumnFormat.entries.forEach { format ->
        add(javax.swing.JRadioButtonMenuItem(DataBundle.message("logs.format.${format.name.lowercase()}"), spec.format == format).apply {
          addActionListener { changeColumn(spec.field) { it.copy(format = format) } }
        })
      }
    })
    add(item("logs.column.width.reset") { changeColumn(spec.field) { it.copy(width = 0) } })
    add(item("logs.column.add.more") { addColumnPopup() })
    addSeparator()
    if (spec.field != LogCells.SOURCE) {
      add(item("logs.filter.exists") { filterBar.add(LogFilter(spec.field, null)) })
      add(item("logs.fields.values") { fields.firstOrNull { it.name == spec.field }?.let { fieldList.showValues(it, com.intellij.ui.awt.RelativePoint.getCenterOf(tables.main)) } })
    }
    if (spec.field == stream.timeField) add(item(if (ascending) "logs.order.newest.first" else "logs.order.oldest.first") { ascending = !ascending; search() })
    add(item("logs.copy.name") { CopyPasteManager.getInstance().setContents(StringSelection(spec.field)) })
  }

  private fun addColumnPopup() {
    val choices = (listOf(LogCells.SOURCE) + fields.map { it.name }).filterNot(::isColumn)
    JBPopupFactory.getInstance().createPopupChooserBuilder(choices).setTitle(DataBundle.message("logs.column.add")).setNamerForFiltering { it }
      .setItemChosenCallback { toggleColumn(it) }.createPopup().showInCenterOf(tables.main)
  }

  // ---- The rows and the detail ----

  private fun selectedRecords(): List<LogRecord> = tables.main.selectedRows.sorted().mapNotNull { model.records.getOrNull(it) }

  private fun rowMouse(table: JBTable) = object : MouseAdapter() {
    override fun mousePressed(e: MouseEvent) = popup(e)
    override fun mouseReleased(e: MouseEvent) = popup(e)

    private fun popup(e: MouseEvent) {
      if (!e.isPopupTrigger) return
      val row = table.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
      if (!table.isRowSelected(row)) table.selectionModel.setSelectionInterval(row, row)
      val column = table.columnAtPoint(e.point)
      val spec = column.takeIf { it >= 0 }?.let { model.columns[table.convertColumnIndexToModel(it)] }
      val record = model.records[row]
      JPopupMenu().apply {
        if (spec != null && spec.field != LogCells.SOURCE) {
          val value = record.text(spec.field)
          if (value != null) {
            add(item("logs.filter.for.value", spec.field) { filterBar.add(LogFilter(spec.field, value)) })
            add(item("logs.filter.out.value", spec.field) { filterBar.add(LogFilter(spec.field, value, negate = true)) })
            add(item("logs.search.add") { addToSearch(spec.field, value, false) })
            add(item("logs.search.exclude") { addToSearch(spec.field, value, true) })
            add(item("logs.copy.value") { CopyPasteManager.getInstance().setContents(StringSelection(value)) })
            addSeparator()
          }
        }
        val trace = LogFields.first(LogFields.TRACE, record.fields.keys)
        trace?.let { field -> record.text(field) }?.let { value ->
          add(item("logs.trace.show", value) { showTrace(trace, value) })
        }
        add(item("logs.context.action") { showContext(record) })
        addSeparator()
        add(item("logs.copy.json") { copySelected() })
        add(item("logs.copy.rows") { copyRows() })
      }.show(e.component, e.x, e.y)
    }
  }

  private fun showDetail() {
    val record = selectedRecords().firstOrNull()
    detailModel.rowCount = 0
    if (record == null) {
      detailJson.show("", "json")
      return
    }
    val time = record.time?.let { LogCells.time(it, ColumnFormat.TIME_LOCAL) }
    if (time != null) detailModel.addRow(arrayOf(stream.timeField, time))
    record.fields.toSortedMap().forEach { (name, value) -> if (name != stream.timeField && name != "_id" && name != "_index") detailModel.addRow(arrayOf(name, LogCells.pretty(value))) }
    detailModel.addRow(arrayOf("_index", record.index))
    detailModel.addRow(arrayOf("_id", record.id))
    detailJson.show(PRETTY.toJson(json(record)), "json")
    LogLinks.show(detailText, text(record))
  }

  /** The message and the other long text fields of [record], for the text tab with the links to the code. */
  private fun text(record: LogRecord): String {
    val message = messageField?.let { record.text(it) }
    val long = record.fields.filter { (name, value) ->
      name != messageField && value is com.google.gson.JsonPrimitive && value.isString && (value.asString.contains('\n') || value.asString.length > LONG_TEXT)
    }
    return buildString {
      message?.let { append(it).append("\n") }
      long.forEach { (name, value) -> append("\n--- ").append(name).append(" ---\n").append(value.asString).append("\n") }
    }.ifBlank { record.text(LogCells.SOURCE) ?: LogCells.summary(record, stream.timeField) }
  }

  private val messageField: String? get() = LogFields.first(LogFields.MESSAGE, fields.map { it.name }) ?: LogFields.first(LogFields.MESSAGE, model.records.firstOrNull()?.fields?.keys.orEmpty())

  /** Shows all records of the trace [value] in the time range: the query and the other filters go away. */
  private fun showTrace(field: String, value: String) {
    queryField.text = ""
    filterBar.setFilters(listOf(LogFilter(field, value)))
    saveLayout { it.copy(filters = filterBar.filters) }
    search()
  }

  private fun showContext(record: LogRecord) {
    val time = record.time ?: return
    LogContextDialog(project, record, tables.currentColumns().ifEmpty { layout.columns }, this) { filters, before, after, done ->
      background({ session -> LogContext.around(logsOf(session), stream, time, filters, before + 1, after) },
                 failed = { e -> done(null, e.message ?: e.javaClass.simpleName) }) { done(it, null) }
    }.show()
  }

  private fun detailMouse() = object : MouseAdapter() {
    override fun mousePressed(e: MouseEvent) = popup(e)
    override fun mouseReleased(e: MouseEvent) = popup(e)

    private fun popup(e: MouseEvent) {
      if (!e.isPopupTrigger) return
      val row = detailTable.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
      detailTable.selectionModel.setSelectionInterval(row, row)
      val field = detailModel.getValueAt(row, 0) as String
      val value = detailModel.getValueAt(row, 1) as String
      val record = selectedRecords().firstOrNull() ?: return
      val raw = record.text(field) ?: value
      JPopupMenu().apply {
        if (!field.startsWith("_")) {
          add(item("logs.filter.for.value", field) { filterBar.add(LogFilter(field, raw)) })
          add(item("logs.filter.out.value", field) { filterBar.add(LogFilter(field, raw, negate = true)) })
          add(item("logs.filter.exists") { filterBar.add(LogFilter(field, null)) })
          add(item(if (isColumn(field)) "logs.column.remove" else "logs.column.add") { toggleColumn(field) })
          add(item("logs.search.add") { addToSearch(field, raw, false) })
          add(item("logs.search.exclude") { addToSearch(field, raw, true) })
          addSeparator()
        }
        add(item("logs.copy.value") { CopyPasteManager.getInstance().setContents(StringSelection(value)) })
        add(item("logs.copy.name") { CopyPasteManager.getInstance().setContents(StringSelection(field)) })
      }.show(e.component, e.x, e.y)
    }
  }

  private fun json(record: LogRecord): JsonObject = JsonObject().apply {
    addProperty("_index", record.index)
    addProperty("_id", record.id)
    record.time?.let { addProperty(stream.timeField, it.toString()) }
    record.fields.forEach { (name, value) -> if (name != stream.timeField) add(name, value) }
  }

  private fun copySelected() {
    val records = selectedRecords().ifEmpty { return }
    CopyPasteManager.getInstance().setContents(StringSelection(records.joinToString("\n") { COMPACT.toJson(json(it)) }))
  }

  /** Copies the selected rows as tab-separated text of the columns. */
  private fun copyRows() {
    val columns = tables.currentColumns()
    val text = selectedRecords().joinToString("\n") { record ->
      columns.joinToString("\t") { LogCells.text(record, it.field, it.format, stream.timeField).orEmpty().replace('\t', ' ').replace('\n', ' ') }
    }
    CopyPasteManager.getInstance().setContents(StringSelection(columns.joinToString("\t") { it.field } + "\n" + text))
  }

  // ---- The field list ----

  override fun addFilter(filter: LogFilter) = filterBar.add(filter)

  override fun addToSearch(field: String, value: String, negate: Boolean) {
    val language = language.selectedItem as? QueryLanguage ?: languages.first()
    queryField.text = LogQueryField.withTerm(queryField.text, field, value, negate, language)
    search()
  }

  /** The actions of a field row in the detail table, in the order of their icons. */
  private enum class DetailAction(val key: String) { FILTER_FOR("logs.filter.for"), FILTER_OUT("logs.filter.out"), COLUMN("logs.column.toggle"), SEARCH("logs.search.add") }

  private fun detailAction(row: Int, action: DetailAction) {
    val field = detailModel.getValueAt(row, 0) as String
    if (field.startsWith("_")) return
    val value = selectedRecords().firstOrNull()?.text(field) ?: detailModel.getValueAt(row, 1) as String
    when (action) {
      DetailAction.FILTER_FOR -> filterBar.add(LogFilter(field, value))
      DetailAction.FILTER_OUT -> filterBar.add(LogFilter(field, value, negate = true))
      DetailAction.COLUMN -> toggleColumn(field)
      DetailAction.SEARCH -> addToSearch(field, value, false)
    }
  }

  private fun detailIcon(row: Int, action: DetailAction): javax.swing.Icon = when (action) {
    DetailAction.FILTER_FOR -> AllIcons.General.Add
    DetailAction.FILTER_OUT -> AllIcons.General.Remove
    DetailAction.COLUMN -> if (isColumn(detailModel.getValueAt(row, 0) as String)) AllIcons.Actions.Close else AllIcons.Nodes.DataTables
    DetailAction.SEARCH -> AllIcons.Actions.Find
  }

  /**
   * The field table of the record detail. The row under the mouse and the selected row show icon buttons at the right
   * end: filter for the value, filter it out, add or remove the column, and add the value to the query text.
   */
  private inner class DetailTable(model: DefaultTableModel) : JBTable(model) {
    private var hoverRow = -1
    private val gap get() = JBUI.scale(4)

    init {
      val mouse = object : MouseAdapter() {
        override fun mouseMoved(e: MouseEvent) {
          val row = rowAtPoint(e.point)
          if (row != hoverRow) { hoverRow = row; repaint() }
        }

        override fun mouseExited(e: MouseEvent) { hoverRow = -1; repaint() }

        override fun mouseClicked(e: MouseEvent) {
          if (e.button != MouseEvent.BUTTON1) return
          val row = rowAtPoint(e.point).takeIf { it >= 0 } ?: return
          actionAt(row, e.x)?.let { detailAction(row, it) }
        }
      }
      addMouseListener(mouse)
      addMouseMotionListener(mouse)
    }

    private fun shows(row: Int) = row in 0 until rowCount && (row == hoverRow || isRowSelected(row)) && !(model.getValueAt(row, 0) as String).startsWith("_")

    private fun iconSize() = AllIcons.General.Add.iconWidth

    /** The x of the first icon in [row]. The icons sit at the right end of the value cell. */
    private fun iconsStart(row: Int): Int {
      val cell = getCellRect(row, columnCount - 1, false)
      return cell.x + cell.width - DetailAction.entries.size * (iconSize() + gap) - gap
    }

    fun actionAt(row: Int, x: Int): DetailAction? {
      if (!shows(row)) return null
      val index = (x - iconsStart(row)) / (iconSize() + gap)
      return if (x >= iconsStart(row) && index in DetailAction.entries.indices) DetailAction.entries[index] else null
    }

    override fun getToolTipText(e: MouseEvent): String? {
      val row = rowAtPoint(e.point)
      return actionAt(row, e.x)?.let { DataBundle.message(it.key) } ?: super.getToolTipText(e)
    }

    override fun paintComponent(g: java.awt.Graphics) {
      super.paintComponent(g)
      val clip = g.clipBounds
      for (row in 0 until rowCount) {
        if (!shows(row)) continue
        val cell = getCellRect(row, columnCount - 1, false)
        if (clip != null && !clip.intersects(cell)) continue
        val start = iconsStart(row)
        g.color = if (isRowSelected(row)) selectionBackground else com.intellij.util.ui.UIUtil.getTableBackground()
        g.fillRect(start - gap, cell.y, cell.x + cell.width - start + gap, cell.height)
        DetailAction.entries.forEachIndexed { index, action ->
          val icon = detailIcon(row, action)
          icon.paintIcon(this, g, start + index * (iconSize() + gap), cell.y + (cell.height - icon.iconHeight) / 2)
        }
      }
    }
  }

  override fun loadValues(field: LogField, done: (FieldValues?, String?) -> Unit) {
    val query = lastQuery ?: query()
    background({ logsOf(it).values(query, field.name, VALUES) }, failed = { e -> done(null, e.message ?: e.javaClass.simpleName) }) { done(it, null) }
  }

  /** The values of [field] for the completion. It blocks, so it runs only in a background thread. */
  private fun blockingValues(field: String): List<String> {
    if (fields.none { (it.name == field || it.name == "$field.keyword") && it.aggregatable }) return emptyList()
    val query = (lastQuery ?: return emptyList()).copy(text = "", filters = emptyList())
    return kotlinx.coroutines.runBlocking { sessions.use(file.connectionId) { logsOf(it).values(query, field, VALUES).values.map { value -> value.first } } }
  }

  // ---- The layout ----

  private fun saveLayout(change: (LogLayout) -> LogLayout) {
    layout = change(layout)
    settings.saveLayout(file.connectionId, streamId, layout)
  }

  private fun applyLook() {
    tables.updateRowHeights(layout.wrap, layout.density)
    tables.main.repaint()
    tables.pinned.repaint()
  }

  private fun applyPanels() {
    histogram.isVisible = layout.histogram
    sideSplit.firstComponent = fieldList.takeIf { layout.fieldList }
    tableSplit.secondComponent = detail.takeIf { layout.detail }
    content.revalidate()
    content.repaint()
  }

  private fun applyLayout(new: LogLayout) {
    layout = new
    settings.saveLayout(file.connectionId, streamId, layout)
    range = TimeRange.Relative(layout.rangeSeconds)
    layout.language?.takeIf { it in languages }?.let { language.selectedItem = it }
    queryField.text = layout.query
    filterBar.setFilters(layout.filters)
    applyColumns()
    applyPanels()
    search()
  }

  // ---- The actions ----

  private fun searchActions(): List<AnAction> = listOf(
    action("logs.action.search", AllIcons.Actions.Execute, { !loading }) { search() },
    action("logs.action.cancel", AllIcons.Actions.Suspend, { loading }) { cancel() },
    toggle("logs.action.live", AllIcons.Actions.Resume, { live }) { on ->
      live = on
      if (on) {
        if (ascending) { ascending = false; search() }
        liveTimer.start()
      }
      else liveTimer.stop()
      showStatus()
    },
    object : DumbAwareAction(DataBundle.message("logs.action.refresh"), null, AllIcons.Actions.Refresh) {
      override fun getActionUpdateThread() = ActionUpdateThread.EDT
      override fun update(e: AnActionEvent) {
        e.presentation.text = if (refreshSeconds == 0) DataBundle.message("logs.action.refresh")
                              else DataBundle.message("logs.refresh.every", TimeRange.shortName(refreshSeconds.toLong()))
      }

      override fun actionPerformed(e: AnActionEvent) {
        val options = listOf(0, 5, 10, 30, 60, 300)
        val names = options.map { if (it == 0) DataBundle.message("logs.refresh.off") else DataBundle.message("logs.refresh.every", TimeRange.shortName(it.toLong())) }
        val step = object : BaseListPopupStep<String>(DataBundle.message("logs.action.refresh"), names) {
          override fun onChosen(selectedValue: String, finalChoice: Boolean): PopupStep<*>? {
            refreshSeconds = options[names.indexOf(selectedValue)]
            refreshTimer.stop()
            if (refreshSeconds > 0) {
              refreshTimer.delay = refreshSeconds * 1000
              refreshTimer.initialDelay = refreshSeconds * 1000
              refreshTimer.start()
            }
            return FINAL_CHOICE
          }
        }
        val component = e.inputEvent?.component
        val popup = JBPopupFactory.getInstance().createListPopup(step)
        if (component != null) popup.showUnderneathOf(component) else popup.showInFocusCenter()
      }
    },
    action("logs.action.history", AllIcons.Vcs.History, { settings.history(file.connectionId).isNotEmpty() }) {
      val list = settings.history(file.connectionId)
      JBPopupFactory.getInstance().createPopupChooserBuilder(list).setTitle(DataBundle.message("logs.action.history")).setNamerForFiltering { it }
        .setItemChosenCallback { queryField.text = it; search() }.createPopup().showUnderneathOf(queryField.component)
    },
  )

  private fun viewActions(): List<AnAction> = listOf(
    action("logs.column.add", AllIcons.General.Add) { addColumnPopup() },
    toggle("logs.action.wrap", AllIcons.Actions.ToggleSoftWrap, { layout.wrap }) { on -> saveLayout { it.copy(wrap = on) }; applyLook() },
    toggle("logs.action.colors", AllIcons.Actions.Colors, { layout.levelColors }) { on -> saveLayout { it.copy(levelColors = on) }; applyLook() },
    object : DefaultActionGroup(DataBundle.message("logs.action.view"), true) {
      init {
        templatePresentation.icon = AllIcons.Actions.Show
        Density.entries.forEach { density ->
          add(toggle("logs.density.${density.name.lowercase()}", null, { layout.density == density }) { saveLayout { it.copy(density = density) }; applyLook() })
        }
        add(Separator.getInstance())
        add(toggle("logs.action.histogram", null, { layout.histogram }) { on -> saveLayout { it.copy(histogram = on) }; applyPanels() })
        add(toggle("logs.action.fields", null, { layout.fieldList }) { on -> saveLayout { it.copy(fieldList = on) }; applyPanels() })
        add(toggle("logs.action.detail", null, { layout.detail }) { on -> saveLayout { it.copy(detail = on) }; applyPanels() })
        add(Separator.getInstance())
        add(action("logs.action.level.field", null) {
          val choices = listOf(DataBundle.message("logs.level.auto")) + fields.map { it.name }
          JBPopupFactory.getInstance().createPopupChooserBuilder(choices).setTitle(DataBundle.message("logs.action.level.field")).setNamerForFiltering { it }
            .setItemChosenCallback { chosen -> saveLayout { it.copy(levelField = if (chosen == choices[0]) "" else chosen) }; applyLook(); search(true) }
            .createPopup().showInCenterOf(tables.main)
        })
        add(action("logs.action.text.limit", null) {
          val text = Messages.showInputDialog(project, DataBundle.message("logs.text.limit.prompt"), DataBundle.message("logs.action.text.limit"), null,
                                              layout.maxCellText.toString(), null) ?: return@action
          text.trim().toIntOrNull()?.takeIf { it >= 0 }?.let { limit -> saveLayout { it.copy(maxCellText = limit) }; applyLook() }
        })
        add(action("logs.action.reset", null) {
          applyLayout(LogLayout(columns = defaultColumns(fields.map { it.name }.toSet()), rangeSeconds = layout.rangeSeconds))
        })
      }

      override fun getActionUpdateThread() = ActionUpdateThread.EDT
    },
    object : DefaultActionGroup(DataBundle.message("logs.action.views"), true) {
      init {
        templatePresentation.icon = AllIcons.Actions.MenuSaveall
      }

      override fun getActionUpdateThread() = ActionUpdateThread.EDT

      override fun getChildren(e: AnActionEvent?): Array<AnAction> {
        val views = settings.views(file.connectionId)
        val list = ArrayList<AnAction>()
        list += action("logs.view.save", null) { saveView() }
        if (views.isNotEmpty()) {
          list += Separator.create(DataBundle.message("logs.view.open"))
          views.forEach { view ->
            list += object : DumbAwareAction(view.name) {
              override fun actionPerformed(e: AnActionEvent) {
                if (view.streamId == streamId) applyLayout(view.layout)
                else SourceFile.open(project, file.tab, file.connectionId, file.connectionName,
                                     dev.restudio.data.api.DataNode(dev.restudio.data.api.NodeKind.VIEW, view.streamId, mapOf(STREAM to view.streamId)), view.streamId)
                    .also { settings.saveLayout(file.connectionId, view.streamId, view.layout) }
              }
            }
          }
          list += Separator.getInstance()
          list += action("logs.view.delete", null) {
            JBPopupFactory.getInstance().createPopupChooserBuilder(views.map { it.name }).setTitle(DataBundle.message("logs.view.delete"))
              .setItemChosenCallback { settings.removeView(file.connectionId, it) }.createPopup().showInCenterOf(tables.main)
          }
          list += action("logs.view.export", null) { exportViews() }
        }
        list += action("logs.view.import", null) { importViews() }
        return list.toTypedArray()
      }
    },
    object : DefaultActionGroup(DataBundle.message("logs.action.export"), true) {
      init {
        templatePresentation.icon = AllIcons.ToolbarDecorator.Export
        add(action("logs.export.csv", null, { model.rowCount > 0 }) { export("csv") })
        add(action("logs.export.json", null, { model.rowCount > 0 }) { export("ndjson") })
      }

      override fun getActionUpdateThread() = ActionUpdateThread.EDT
    },
    action("logs.action.browser", AllIcons.General.Web) {
      val query = lastQuery ?: query()
      background({ logsOf(it).browserUrl(query) }) { url ->
        if (url != null) BrowserUtil.browse(url) else Messages.showInfoMessage(project, DataBundle.message("logs.browser.none"), DataBundle.message("logs.action.browser"))
      }
    },
  )

  private fun saveView() {
    val name = Messages.showInputDialog(project, DataBundle.message("logs.view.name"), DataBundle.message("logs.view.save"), null, stream.title, null)
      ?.trim()?.takeIf { it.isNotEmpty() } ?: return
    saveLayout { it.copy(query = queryField.text.trim(), filters = filterBar.filters, columns = tables.currentColumns().ifEmpty { it.columns }) }
    settings.saveView(LogSavedView(name, file.connectionId, streamId, layout))
  }

  private fun exportViews() {
    val target = FileChooserFactory.getInstance().createSaveFileDialog(FileSaverDescriptor(DataBundle.message("logs.view.export"), "", "json"), project)
      .save(null as java.nio.file.Path?, "log-views.json") ?: return
    target.file.writeText(settings.exportViews(file.connectionId))
  }

  private fun importViews() {
    val descriptor = com.intellij.openapi.fileChooser.FileChooserDescriptorFactory.createSingleFileDescriptor("json")
    val chosen = com.intellij.openapi.fileChooser.FileChooser.chooseFile(descriptor, project, null) ?: return
    val count = runCatching { settings.importViews(file.connectionId, String(chosen.contentsToByteArray(), Charsets.UTF_8)) }
      .getOrElse { e -> return Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, DataBundle.message("logs.view.import")) }
    Messages.showInfoMessage(project, DataBundle.message("logs.view.imported", count), DataBundle.message("logs.view.import"))
  }

  /** Writes the loaded records to a CSV file with the shown columns, or to a JSON file with one record on each line. */
  private fun export(extension: String) {
    val target = FileChooserFactory.getInstance().createSaveFileDialog(FileSaverDescriptor(DataBundle.message("logs.action.export"), "", extension), project)
      .save(null as java.nio.file.Path?, "${stream.title.replace(Regex("[^A-Za-z0-9._-]+"), "_")}.$extension") ?: return
    val records = model.records
    val columns = tables.currentColumns()
    val out: File = target.file
    out.bufferedWriter().use { writer ->
      if (extension == "csv") {
        writer.write(columns.joinToString(",") { csv(it.field) })
        writer.newLine()
        for (record in records) {
          writer.write(columns.joinToString(",") { csv(LogCells.text(record, it.field, it.format, stream.timeField).orEmpty()) })
          writer.newLine()
        }
      }
      else records.forEach { writer.write(COMPACT.toJson(json(it))); writer.newLine() }
    }
    status.text = DataBundle.message("logs.exported", records.size, out.name)
  }

  private fun csv(value: String) = if (value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + value.replace("\"", "\"\"") + "\"" else value

  private fun toggle(key: String, icon: javax.swing.Icon?, selected: () -> Boolean, set: (Boolean) -> Unit): ToggleAction =
    object : DumbAwareToggleAction(DataBundle.message(key), null, icon) {
      override fun getActionUpdateThread() = ActionUpdateThread.EDT
      override fun isSelected(e: AnActionEvent) = selected()
      override fun setSelected(e: AnActionEvent, state: Boolean) = set(state)
    }

  private fun item(key: String, vararg params: Any, run: () -> Unit) = JMenuItem(DataBundle.message(key, *params)).apply { addActionListener { run() } }

  override val loadedRows: Int get() = model.rowCount

  override fun getPreferredFocusedComponent(): JComponent = queryField.component

  /** The test hooks. */
  internal val testModel get() = model
  internal val testFields get() = fields
  internal fun testSearch(text: String) {
    queryField.text = text
    search()
  }

  internal fun testFilter(filter: LogFilter) = filterBar.add(filter)
  internal val testLoading get() = loading
  internal val testStatus: String get() = status.text

  override fun dispose() {
    refreshTimer.stop()
    liveTimer.stop()
    generation++
    job?.cancel()
  }

  companion object {
    const val STREAM = "logStream"
    private const val PAGE = 200
    private const val LONG_TEXT = 200
    private const val LOAD_AHEAD = 30
    private const val VALUES = 10
    private const val LIVE_MILLIS = 3000
    private const val LIVE_PAGE = 500
    private const val MAX_LIVE = 5000
    private val COMPACT = GsonBuilder().disableHtmlEscaping().create()
    private val PRETTY = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()
    private val RANGE_FORMAT = DateTimeFormatter.ofPattern("MMM d, HH:mm:ss")
  }
}
