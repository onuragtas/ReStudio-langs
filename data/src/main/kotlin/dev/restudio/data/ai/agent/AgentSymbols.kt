package dev.restudio.data.ai.agent

import com.intellij.navigation.ChooseByNameContributor
import com.intellij.navigation.ChooseByNameContributorEx
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.FindSymbolParameters
import java.nio.file.Path

/** One declaration that the IDE index found. [line] starts at 1. */
data class AgentSymbol(val name: String, val kind: String, val path: Path, val line: Int, val container: String)

/**
 * Finds declarations with the index of the IDE: the same data as Navigate | Class and Navigate | Symbol. It works for
 * each language that gives the IDE a "go to" contributor.
 */
object AgentSymbols {
  /** The most declarations in one answer. */
  const val MAX_RESULTS = 40

  /** The most names that a part of a name can match. */
  private const val MAX_NAMES = 20

  /**
   * The declarations with the name [query] in the project files. When no name is equal to [query], the names that
   * contain it, without the case, count. It waits for the end of the indexing, so do not call it on the EDT.
   */
  fun find(project: Project, query: String): List<AgentSymbol> = ReadAction.nonBlocking<List<AgentSymbol>> {
    val scope = GlobalSearchScope.projectScope(project)
    val kinds = listOf("class" to ChooseByNameContributor.CLASS_EP_NAME.extensionList, "symbol" to ChooseByNameContributor.SYMBOL_EP_NAME.extensionList)
    val names = LinkedHashSet<String>()
    for ((_, contributors) in kinds) for (contributor in contributors) {
      if (contributor is ChooseByNameContributorEx) contributor.processNames({ names.add(it); true }, scope, null)
      else names.addAll(contributor.getNames(project, false))
    }
    val chosen = matchingNames(names, query)
    val result = LinkedHashMap<String, AgentSymbol>()
    for (name in chosen) for ((kind, contributors) in kinds) for (contributor in contributors) {
      if (result.size >= MAX_RESULTS) break
      val items = ArrayList<NavigationItem>()
      if (contributor is ChooseByNameContributorEx) contributor.processElementsWithName(name, { items.add(it); items.size < MAX_RESULTS }, FindSymbolParameters.wrap(name, scope))
      else items.addAll(contributor.getItemsByName(name, name, project, false))
      for (item in items) {
        val symbol = symbol(name, kind, item) ?: continue
        result.putIfAbsent("${symbol.path}:${symbol.line}:${symbol.name}", symbol)
      }
    }
    result.values.take(MAX_RESULTS)
  }.inSmartMode(project).executeSynchronously()

  /** The names equal to [query]; when there is none, the names that contain it without the case, the short ones first. */
  fun matchingNames(names: Collection<String>, query: String): List<String> {
    val exact = names.filter { it == query }
    if (exact.isNotEmpty()) return exact
    return names.filter { it.contains(query, ignoreCase = true) }.sortedWith(compareBy({ it.length }, { it })).take(MAX_NAMES)
  }

  /** The symbols as lines for the model, with the paths relative to [root]. */
  fun format(symbols: List<AgentSymbol>, root: Path): String = symbols.joinToString("\n") { symbol ->
    val base = listOfNotNull(root, runCatching { root.toRealPath() }.getOrNull()).firstOrNull { symbol.path.startsWith(it) }
    val path = if (base != null) base.relativize(symbol.path).toString().replace('\\', '/') else symbol.path.toString()
    "$path:${symbol.line}: ${symbol.kind} ${symbol.name}" + if (symbol.container.isEmpty()) "" else " (${symbol.container})"
  }

  private fun symbol(name: String, kind: String, item: NavigationItem): AgentSymbol? {
    val element = item as? PsiElement ?: return null
    val navigation = element.navigationElement
    val file = navigation.containingFile?.virtualFile ?: return null
    val path = runCatching { file.toNioPath() }.getOrNull() ?: return null
    val document = FileDocumentManager.getInstance().getDocument(file)
    val offset = navigation.textOffset.coerceAtLeast(0)
    val line = if (document != null && offset <= document.textLength) document.getLineNumber(offset) + 1 else 1
    val presentation = item.presentation
    val container = presentation?.locationString.orEmpty().trim().removePrefix("(").removeSuffix(")")
    return AgentSymbol(presentation?.presentableText ?: name, kind, path, line, container)
  }
}
