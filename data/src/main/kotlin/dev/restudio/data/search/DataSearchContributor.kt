@file:Suppress("DEPRECATION")

package dev.restudio.data.search

import com.intellij.icons.AllIcons
import com.intellij.ide.actions.searcheverywhere.FoundItemDescriptor
import com.intellij.ide.actions.searcheverywhere.SearchEverywhereContributor
import com.intellij.ide.actions.searcheverywhere.SearchEverywhereContributorFactory
import com.intellij.ide.actions.searcheverywhere.WeightedSearchEverywhereContributor
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.Processor
import dev.restudio.data.DataBundle
import dev.restudio.data.api.NodeKind
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataSessions
import dev.restudio.data.ui.DataObjectNavigation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.swing.Icon
import javax.swing.JList
import javax.swing.ListCellRenderer

/**
 * Makes the "Database" tab of Search Everywhere.
 *
 * The tab uses the old contributor API, because the new API has no public way to add a tab yet. The new Search
 * Everywhere shows the old contributors too.
 */
class DataSearchContributorFactory : SearchEverywhereContributorFactory<DataSearchIndex.Match> {
  override fun createContributor(initEvent: AnActionEvent): SearchEverywhereContributor<DataSearchIndex.Match> =
    DataSearchContributor(initEvent.project)
}

/**
 * Finds the tables, the views, the schemas, the collections, the topics, the indexes and the Redis keys of all the
 * connections. The search reads only the saved indexes ([DataSearchIndex]), so a key press does not reach a database.
 */
class DataSearchContributor(private val project: Project?) : WeightedSearchEverywhereContributor<DataSearchIndex.Match> {
  init {
    // An open connection without an index gets one now, so the next search finds its objects.
    // The index files load in the background, not on the EDT.
    if (project != null) {
      val sessions = DataSessions.getInstance(project)
      sessions.scope.launch(Dispatchers.IO) {
        val index = DataSearchIndex.getInstance()
        for (config in DataConnections.getInstance().all) {
          if (sessions.isConnected(config.id) && index.index(config.id) == null) index.rebuild(project, config.id)
        }
      }
    }
  }

  override fun getSearchProviderId(): String = ID

  override fun getGroupName(): String = DataBundle.message("search.tab")

  override fun getSortWeight(): Int = SORT_WEIGHT

  override fun showInFindResults(): Boolean = false

  override fun isShownInSeparateTab(): Boolean = true

  override fun isDumbAware(): Boolean = true

  override fun isEmptyPatternSupported(): Boolean = false

  override fun fetchWeightedElements(pattern: String, progressIndicator: ProgressIndicator, consumer: Processor<in FoundItemDescriptor<DataSearchIndex.Match>>) {
    if (project == null || pattern.isBlank()) return
    val matches = DataSearchIndex.getInstance().search(pattern, DataConnections.getInstance().all, progressIndicator::checkCanceled)
    for (match in matches) {
      if (!consumer.process(FoundItemDescriptor(match, match.weight))) return
    }
  }

  override fun processSelectedItem(selected: DataSearchIndex.Match, modifiers: Int, searchText: String): Boolean {
    val project = project ?: return false
    // The popup closes first. The editor and the tree then get the focus.
    ApplicationManager.getApplication().invokeLater({ DataObjectNavigation.navigate(project, selected.config.id, selected.item) }, project.disposed)
    return true
  }

  override fun getElementsRenderer(): ListCellRenderer<in DataSearchIndex.Match> = Renderer()

  private class Renderer : ColoredListCellRenderer<DataSearchIndex.Match>() {
    override fun customizeCellRenderer(list: JList<out DataSearchIndex.Match>, value: DataSearchIndex.Match?, index: Int, selected: Boolean, hasFocus: Boolean) {
      value ?: return
      icon = icon(value.item.node.kind)
      append(value.item.searchName)
      val location = listOf(value.config.name) + value.item.trail.filter { it.kind == NodeKind.DATABASE || it.kind == NodeKind.SCHEMA }.map { it.name }
      append("  " + location.joinToString(" / "), SimpleTextAttributes.GRAYED_ATTRIBUTES)
    }
  }

  companion object {
    const val ID = "ReStudioDataSearch"
    private const val SORT_WEIGHT = 500

    fun icon(kind: NodeKind): Icon = when (kind) {
      NodeKind.DATABASE, NodeKind.SCHEMA -> AllIcons.Nodes.DataSchema
      NodeKind.FOLDER -> AllIcons.Nodes.Folder
      NodeKind.TABLE, NodeKind.VIEW, NodeKind.COLLECTION -> AllIcons.Nodes.DataTables
      NodeKind.COLUMN -> AllIcons.Nodes.DataColumn
      NodeKind.KEY -> AllIcons.Nodes.Constant
      NodeKind.OTHER -> AllIcons.Nodes.Property
    }
  }
}
