package dev.restudio.core.navigation

import com.intellij.openapi.vfs.VirtualFile

/** A path in a source text. The [start] and the [end] are the part to click, and [candidates] are the possible paths. */
data class PathInText(val start: Int, val end: Int, val candidates: List<String>)

/**
 * Finds the file that a text in the source names, for example `"./config.json"`, `filepath.Join("testdata", "a.json")` or
 * `Include="..\Shop\Shop.csproj"`. A language server knows only the imports.
 */
object FilePaths {
  private const val MAX_LENGTH = 400
  private const val QUOTES = "\"'`"

  /** The directories that a web server shows as `/`. */
  private val WEB_ROOTS = listOf("public", "static", "wwwroot", "web", "webroot")

  private val ARGUMENTS_BEFORE = Regex("""(?:(["'`])([^"'`\\]+)\1\s*,\s*)+$""")
  private val ARGUMENT = Regex("""(["'`])([^"'`\\]+)\1""")
  private val EMBED = Regex("""^\s*//go:embed\s""")

  /** Returns the path around [offset], or `null` when no text there can be a path. The file can still be missing. */
  fun at(text: CharSequence, offset: Int): PathInText? {
    if (offset !in 0..text.length) return null
    val from = text.lastIndexOf('\n', offset - 1) + 1
    val to = text.indexOf('\n', offset).let { if (it < 0) text.length else it }
    if (to - from > 10_000) return null
    val line = text.substring(from, to)
    val column = offset - from
    val quoted = if (EMBED.containsMatchIn(line)) word(line, column) else quoted(line, column)
    val (start, end) = quoted ?: return null
    val candidates = candidates(line.substring(start, end), line.substring(0, (start - 1).coerceAtLeast(0)))
    return if (candidates.isEmpty()) null else PathInText(from + start, from + end, candidates)
  }

  private fun word(line: String, column: Int): Pair<Int, Int>? {
    var start = column
    var end = column
    while (start > 0 && !line[start - 1].isWhitespace()) start--
    while (end < line.length && !line[end].isWhitespace()) end++
    return if (start < end) start to end else null
  }

  private fun quoted(line: String, column: Int): Pair<Int, Int>? {
    var i = 0
    while (i < line.length && i <= column) {
      val quote = line[i]
      if (quote !in QUOTES) {
        i++
        continue
      }
      var end = i + 1
      // A path of Windows can have `\` before the quote only in a broken text, so each `\` hides the next quote.
      while (end < line.length && line[end] != quote) end += if (line[end] == '\\' && line.getOrNull(end + 1) == quote) 2 else 1
      // An apostrophe in a comment has no end.
      if (end >= line.length) i++
      else if (column in i + 1..end) return if (end > i + 1) i + 1 to end else null
      else i = end + 1
    }
    return null
  }

  private fun candidates(quoted: String, before: String): List<String> {
    if (quoted.length > MAX_LENGTH || "://" in quoted || quoted.any { it in "*<>|\n" }) return emptyList()
    var path = quoted.replace("\\\\", "/").replace('\\', '/')
    // `${root}/config.json` and `$"{root}/config.json"`: the rest starts at a directory that the source does not show.
    val expression = path.lastIndexOf('}')
    if (expression >= 0) path = path.substring(expression + 1).takeIf { it.startsWith("/") } ?: return emptyList()
    path = path.substringBefore('?').substringBefore('#').trim()
    if (path.none(Char::isLetterOrDigit)) return emptyList()
    val joined = ARGUMENTS_BEFORE.find(before)?.let { arguments ->
      ARGUMENT.findAll(arguments.value).joinToString("/") { it.groupValues[2].trim('/') } + "/" + path.trimStart('/')
    }
    // A single word is a path only next to other parts.
    val own = path.takeIf { '/' in it.trim('/') || it.startsWith("/") || extension(it) }
    return listOfNotNull(joined, own)
  }

  private fun extension(path: String): Boolean = path.substringAfterLast('.', "").let { it.isNotEmpty() && it.length <= 10 && it.all(Char::isLetterOrDigit) }

  /**
   * Looks for [path] in [directory] and then in the directories above it, up to [root]. A program can start in each of them.
   * Returns a directory only for a path with more than one part.
   */
  fun find(path: String, directory: VirtualFile, root: VirtualFile?): VirtualFile? {
    val relative = path.trimStart('/')
    val isFromRoot = path.startsWith("/")
    var current: VirtualFile? = directory
    while (current != null) {
      current.findFileByRelativePath(relative)?.takeIf { accepts(it, relative) }?.let { return it }
      if (isFromRoot) for (web in WEB_ROOTS) current.findChild(web)?.findFileByRelativePath(relative)?.takeIf { accepts(it, relative) }?.let { return it }
      if (root == null || current == root) break
      current = current.parent
    }
    return if (isFromRoot) directory.fileSystem.findFileByPath(path)?.takeIf { accepts(it, relative) } else null
  }

  private fun accepts(file: VirtualFile, relative: String) = !file.isDirectory || relative.trim('/').contains('/') && relative.any(Char::isLetterOrDigit)
}
