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

/** One place that uses a declaration. [line] starts at 1, [text] is the line. */
data class AgentUsage(val path: Path, val line: Int, val text: String)

/** The declarations of a name and the places that use them. [more] is true when the list stopped at its limit. */
data class AgentUsages(val declarations: List<AgentSymbol>, val usages: List<AgentUsage>, val more: Boolean)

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
  fun find(project: Project, query: String): List<AgentSymbol> =
    ReadAction.nonBlocking<List<AgentSymbol>> { declarations(project, query).map { it.first } }.inSmartMode(project).executeSynchronously()

  /** The most places in one answer of [usages]. */
  const val MAX_USAGES = 100

  /**
   * The places in the project files that use the declarations with the name [query]. It waits for the end of the
   * indexing, so do not call it on the EDT.
   */
  fun usages(project: Project, query: String): AgentUsages = ReadAction.nonBlocking<AgentUsages> {
    val found = declarations(project, query).take(MAX_DECLARATIONS)
    val scope = GlobalSearchScope.projectScope(project)
    val places = LinkedHashMap<String, AgentUsage>()
    var more = false
    for ((_, element) in found) {
      com.intellij.psi.search.searches.ReferencesSearch.search(element, scope).forEach(com.intellij.util.Processor { reference ->
        if (places.size >= MAX_USAGES) {
          more = true
          return@Processor false
        }
        usage(reference)?.let { places.putIfAbsent("${it.path}:${it.line}:${it.text}", it) }
        true
      })
    }
    AgentUsages(found.map { it.first }, places.values.toList(), more)
  }.inSmartMode(project).executeSynchronously()

  private const val MAX_DECLARATIONS = 5

  private fun usage(reference: com.intellij.psi.PsiReference): AgentUsage? {
    val element = reference.element
    val file = element.containingFile?.virtualFile ?: return null
    val path = runCatching { file.toNioPath() }.getOrNull() ?: return null
    val document = FileDocumentManager.getInstance().getDocument(file) ?: return null
    val offset = (element.textRange.startOffset + reference.rangeInElement.startOffset).coerceIn(0, document.textLength)
    val line = document.getLineNumber(offset)
    val text = document.getText(com.intellij.openapi.util.TextRange(document.getLineStartOffset(line), document.getLineEndOffset(line))).trim()
    return AgentUsage(path, line + 1, if (text.length > 200) text.take(200) + "…" else text)
  }

  /**
   * The declarations with exactly the name [query] for a rename. [file], when it is given, keeps only the declarations
   * in that file. Call it in a read action in smart mode.
   */
  fun renameTargets(project: Project, query: String, file: Path?): List<Pair<AgentSymbol, PsiElement>> =
    declarations(project, query, exact = true).filter { file == null || it.first.path == file || runCatching { it.first.path.toRealPath() == file.toRealPath() }.getOrDefault(false) }

  private fun declarations(project: Project, query: String, exact: Boolean = false): List<Pair<AgentSymbol, PsiElement>> {
    val scope = GlobalSearchScope.projectScope(project)
    val kinds = listOf("class" to ChooseByNameContributor.CLASS_EP_NAME.extensionList, "symbol" to ChooseByNameContributor.SYMBOL_EP_NAME.extensionList)
    val names = LinkedHashSet<String>()
    for ((_, contributors) in kinds) for (contributor in contributors) {
      if (contributor is ChooseByNameContributorEx) contributor.processNames({ names.add(it); true }, scope, null)
      else names.addAll(contributor.getNames(project, false))
    }
    val chosen = if (exact) names.filter { it == query } else matchingNames(names, query)
    val result = LinkedHashMap<String, Pair<AgentSymbol, PsiElement>>()
    for (name in chosen) for ((kind, contributors) in kinds) for (contributor in contributors) {
      if (result.size >= MAX_RESULTS) break
      val items = ArrayList<NavigationItem>()
      if (contributor is ChooseByNameContributorEx) contributor.processElementsWithName(name, { items.add(it); items.size < MAX_RESULTS }, FindSymbolParameters.wrap(name, scope))
      else items.addAll(contributor.getItemsByName(name, name, project, false))
      for (item in items) {
        val symbol = symbol(name, kind, item) ?: continue
        result.putIfAbsent("${symbol.path}:${symbol.line}:${symbol.name}", symbol to (item as PsiElement))
      }
    }
    return result.values.take(MAX_RESULTS)
  }

  /** The names equal to [query]; when there is none, the names that contain it without the case, the short ones first. */
  fun matchingNames(names: Collection<String>, query: String): List<String> {
    val exact = names.filter { it == query }
    if (exact.isNotEmpty()) return exact
    return names.filter { it.contains(query, ignoreCase = true) }.sortedWith(compareBy({ it.length }, { it })).take(MAX_NAMES)
  }

  /** The symbols as lines for the model, with the paths relative to [root]. */
  fun format(symbols: List<AgentSymbol>, root: Path): String = symbols.joinToString("\n") { symbol ->
    "${relative(symbol.path, root)}:${symbol.line}: ${symbol.kind} ${symbol.name}" + if (symbol.container.isEmpty()) "" else " (${symbol.container})"
  }

  /** The usages as lines for the model: first the declarations, then each place with its line. */
  fun format(usages: AgentUsages, root: Path): String = buildString {
    append("Declarations:\n").append(format(usages.declarations, root))
    if (usages.usages.isEmpty()) {
      append("\nNo usages in the project.")
      return@buildString
    }
    append("\nUsages (${usages.usages.size}):\n")
    append(usages.usages.joinToString("\n") { "${relative(it.path, root)}:${it.line}: ${it.text}" })
    if (usages.more) append("\n[More usages. The list stops at $MAX_USAGES.]")
  }

  private fun relative(path: Path, root: Path): String {
    val base = listOfNotNull(root, runCatching { root.toRealPath() }.getOrNull()).firstOrNull { path.startsWith(it) }
    return if (base != null) base.relativize(path).toString().replace('\\', '/') else path.toString()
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
