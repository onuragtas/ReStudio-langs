package dev.restudio.data.ai.agent

import com.intellij.icons.AllIcons
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.ListSelectionModel

/** What the side panel shows. [used] and [limit] are the context tokens; [counted] is false for an estimate. */
data class AgentSidebarState(
  val title: String,
  val model: String,
  val used: Int,
  val limit: Int,
  val counted: Boolean,
  val chat: AgentUsageTotals,
  val today: AgentUsageTotals,
  val month: AgentUsageTotals,
  val all: AgentUsageTotals,
  val files: List<AgentFileChange>,
  val chats: List<AgentSavedChat>,
  val currentChat: String,
)

/**
 * The side panel of the agent, as the session panel of opencode: the session and its model, the context use, the
 * cost of the chat, of today, of the month and of all chats, the files that the agent changed with their line counts,
 * and the list of the sessions. A click on a file shows its changes; a click on a session opens it.
 */
class AgentSidebar(
  private val openChat: (String) -> Unit,
  private val openFile: (AgentFileChange) -> Unit,
) : JPanel(BorderLayout()) {
  private val title = JBLabel().apply { font = JBFont.label().asBold().biggerOn(1f) }
  private val model = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
  private val bar = JProgressBar(0, 100).apply { getAccessibleContext().accessibleName = DataBundle.message("agent.side.context") }
  private val context = JBLabel()
  private val cost = JBLabel()
  private val fileModel = DefaultListModel<AgentFileChange>()
  private val fileList = JBList(fileModel).apply {
    selectionMode = ListSelectionModel.SINGLE_SELECTION
    emptyText.text = DataBundle.message("agent.side.files.none")
    visibleRowCount = 6
    getAccessibleContext().accessibleName = DataBundle.message("agent.side.files")
    cellRenderer = object : ColoredListCellRenderer<AgentFileChange>() {
      override fun customizeCellRenderer(list: JList<out AgentFileChange>, value: AgentFileChange?, index: Int, selected: Boolean, focus: Boolean) {
        value ?: return
        icon = if (value.created) AllIcons.General.Add else AllIcons.Actions.Edit
        append(value.path.substringAfterLast('/'))
        value.path.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }?.let { append("  $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
        append("  +${value.added}", SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, ADDED))
        append(" −${value.removed}", SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, REMOVED))
        toolTipText = value.path
      }
    }
  }
  private val chatModel = DefaultListModel<AgentSavedChat>()
  private var current = ""
  private val chatList = JBList(chatModel).apply {
    selectionMode = ListSelectionModel.SINGLE_SELECTION
    emptyText.text = DataBundle.message("agent.history.empty")
    getAccessibleContext().accessibleName = DataBundle.message("agent.side.sessions")
    cellRenderer = object : ColoredListCellRenderer<AgentSavedChat>() {
      override fun customizeCellRenderer(list: JList<out AgentSavedChat>, value: AgentSavedChat?, index: Int, selected: Boolean, focus: Boolean) {
        value ?: return
        val mine = value.id == current
        append(value.title.ifEmpty { "…" }, if (mine) SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
        append("  " + ago(value.updated), SimpleTextAttributes.GRAYED_ATTRIBUTES)
        if (value.usage.hasCost) append("  " + AgentUsageTotals.money(value.usage.cost), SimpleTextAttributes.GRAYED_ATTRIBUTES)
      }
    }
  }

  init {
    border = JBUI.Borders.customLineLeft(JBColor.border())
    val top = JPanel(VerticalLayout(JBUI.scale(4))).apply {
      border = JBUI.Borders.empty(8, 10, 4, 10)
      add(title)
      add(model)
      add(section("agent.side.context"))
      add(bar)
      add(context)
      add(section("agent.side.cost"))
      add(cost)
      add(section("agent.side.files"))
      add(JBScrollPane(fileList).apply { border = JBUI.Borders.empty() })
      add(section("agent.side.sessions"))
    }
    add(top, BorderLayout.NORTH)
    add(JBScrollPane(chatList).apply { border = JBUI.Borders.empty(0, 10, 8, 10) }, BorderLayout.CENTER)
    fileList.addMouseListener(object : MouseAdapter() {
      override fun mouseClicked(e: MouseEvent) {
        val index = fileList.locationToIndex(e.point).takeIf { it >= 0 && fileList.getCellBounds(it, it)?.contains(e.point) == true } ?: return
        openFile(fileModel[index])
      }
    })
    chatList.addMouseListener(object : MouseAdapter() {
      override fun mouseClicked(e: MouseEvent) {
        val index = chatList.locationToIndex(e.point).takeIf { it >= 0 && chatList.getCellBounds(it, it)?.contains(e.point) == true } ?: return
        chatModel[index].id.takeIf { it != current }?.let(openChat)
      }
    })
  }

  private fun section(key: String) = JBLabel(DataBundle.message(key).uppercase()).apply {
    font = JBFont.small().asBold()
    foreground = UIUtil.getContextHelpForeground()
    border = JBUI.Borders.emptyTop(8)
  }

  fun show(state: AgentSidebarState) {
    title.text = state.title.ifEmpty { DataBundle.message("agent.side.new") }
    model.text = state.model
    val percent = if (state.limit > 0) (state.used.toLong() * 100 / state.limit).toInt().coerceIn(0, 100) else 0
    bar.value = percent
    context.text = DataBundle.message(if (state.counted) "agent.usage.context" else "agent.usage.context.estimated",
                                      AgentUsageTotals.tokens(state.used.toLong()), AgentUsageTotals.tokens(state.limit.toLong()), percent)
    cost.text = DataBundle.message("agent.side.cost.text", money(state.chat), AgentUsageTotals.tokens(state.chat.input), AgentUsageTotals.tokens(state.chat.output),
                                   AgentUsageTotals.tokens(state.chat.cachedInput), state.chat.requests, money(state.today), money(state.month), money(state.all))
    fileModel.clear()
    state.files.forEach(fileModel::addElement)
    current = state.currentChat
    chatModel.clear()
    state.chats.forEach(chatModel::addElement)
    revalidate()
    repaint()
  }

  /** The texts of the panel, for the tests. */
  internal val texts: List<String>
    get() = listOf(title.text, model.text, context.text, cost.text) + (0 until fileModel.size()).map { fileModel[it].let { f -> "${f.path} +${f.added} −${f.removed}" } } +
            (0 until chatModel.size()).map { chatModel[it].title }

  private fun money(totals: AgentUsageTotals) = if (totals.hasCost) AgentUsageTotals.money(totals.cost) else "-"

  companion object {
    private val ADDED = JBColor(java.awt.Color(0x2E, 0x7D, 0x32), java.awt.Color(0x6A, 0xAB, 0x73))
    private val REMOVED = JBColor(java.awt.Color(0xC6, 0x28, 0x28), java.awt.Color(0xE0, 0x6C, 0x75))

    /** A short age, such as "5m", "3h" or "2d". */
    fun ago(time: Long, now: Long = System.currentTimeMillis()): String {
      val minutes = ((now - time) / 60_000).coerceAtLeast(0)
      return when {
        minutes < 1 -> DataBundle.message("agent.side.now")
        minutes < 60 -> "${minutes}m"
        minutes < 24 * 60 -> "${minutes / 60}h"
        else -> "${minutes / (24 * 60)}d"
      }
    }
  }
}
