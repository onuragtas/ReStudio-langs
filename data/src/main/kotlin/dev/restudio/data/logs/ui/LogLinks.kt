package dev.restudio.data.logs.ui

import com.intellij.execution.filters.Filter
import com.intellij.execution.filters.OpenFileHyperlinkInfo
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope

/**
 * The links from a log text to the code. The console of the IDE already links the Java stack traces. [SourceLineFilter]
 * links the `file:line` forms of the other languages, for example Go, Python, PHP, .NET and Node.
 */
object LogLinks {
  /** A console for [project] with the filters of the IDE and [SourceLineFilter]. */
  fun console(project: Project): ConsoleView {
    val builder = TextConsoleBuilderFactory.getInstance().createBuilder(project)
    builder.addFilter(SourceLineFilter(project))
    builder.setViewer(true)
    return builder.console
  }

  fun show(console: ConsoleView, text: String) {
    console.clear()
    console.print(text, ConsoleViewContentType.NORMAL_OUTPUT)
  }

  /** A file name and a line in a log text. [start] and [end] are the offsets of the link in the line. */
  data class SourceLine(val path: String, val line: Int, val start: Int, val end: Int)

  private val PATTERNS = listOf(
    // Python: File "/app/shop/views.py", line 42, in create
    Regex("""File "([^"]+\.\w+)", line (\d+)"""),
    // PHP: in /var/www/src/Order.php on line 42, and #0 /var/www/src/Order.php(42): ...
    Regex("""in (\S+\.php) on line (\d+)"""),
    Regex("""#\d+ (\S+\.php)\((\d+)\)"""),
    // .NET: in /src/Shop/OrderService.cs:line 42
    Regex("""in (\S+\.(?:cs|fs|vb)):line (\d+)"""),
    // Ruby: /app/models/order.rb:42:in `place'
    // Go, Node, Rust, Kotlin, C and many others: /app/order.go:42, (file:///app/order.js:42:7), src/main.rs:42:5
    Regex("""(?<![\w/.])((?:[A-Za-z]:)?[\w@~./\\-]*[\w-]+\.(?:go|py|php|rb|js|mjs|cjs|ts|tsx|jsx|kt|kts|java|scala|groovy|rs|c|cc|cpp|h|hpp|cs|swift|dart|ex|exs|erl|lua|pl|vue|svelte)):(\d+)"""),
  )

  private val JVM_FRAME = Regex("""^\s*at [\w$.<>]+\(""")
  private val JVM_EXTENSIONS = setOf("java", "kt", "kts", "scala", "groovy")

  /** The `file:line` links of one line of text. */
  fun find(line: String): List<SourceLine> {
    val found = ArrayList<SourceLine>()
    // The exception filter of the IDE links a JVM frame such as "at a.B.c(B.java:42)".
    val jvmFrame = JVM_FRAME.containsMatchIn(line)
    for (pattern in PATTERNS) {
      for (match in pattern.findAll(line)) {
        val group = match.groups[1] ?: continue
        if (found.any { group.range.first <= it.end && it.start <= group.range.last }) continue
        val number = match.groupValues[2].toIntOrNull() ?: continue
        if (jvmFrame && group.value.substringAfterLast('.') in JVM_EXTENSIONS) continue
        found += SourceLine(group.value.replace(Regex("^/{2,}"), "/"), number, group.range.first, match.range.last + 1)
      }
    }
    return found.sortedBy { it.start }
  }

  /**
   * The project file of [path]: the file with the same name whose path ends with the most path parts of [path]. A
   * container path such as /app/src/order.go then finds src/order.go of the project.
   */
  fun resolve(project: Project, path: String): VirtualFile? {
    val parts = path.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
    val name = parts.lastOrNull() ?: return null
    val candidates = runReadActionBlocking { FilenameIndex.getVirtualFilesByName(name, GlobalSearchScope.projectScope(project)) }
    return candidates.maxByOrNull { file -> matchingParts(file.path.split('/'), parts) }
  }

  private fun matchingParts(file: List<String>, parts: List<String>): Int {
    var count = 0
    while (count < file.size && count < parts.size && file[file.size - 1 - count] == parts[parts.size - 1 - count]) count++
    return count
  }

  /** Links the `file:line` forms to the files of the project. A file that the project does not have gets no link. */
  class SourceLineFilter(private val project: Project) : Filter {
    override fun applyFilter(line: String, entireLength: Int): Filter.Result? {
      val lineStart = entireLength - line.length
      val items = find(line).mapNotNull { source ->
        val file = resolve(project, source.path) ?: return@mapNotNull null
        Filter.ResultItem(lineStart + source.start, lineStart + source.end, OpenFileHyperlinkInfo(project, file, (source.line - 1).coerceAtLeast(0)))
      }
      return if (items.isEmpty()) null else Filter.Result(items)
    }
  }
}
