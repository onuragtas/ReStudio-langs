package dev.restudio.php.include

/** A PHP file that the include analysis reads. [path] is absolute, with `/`. */
class PhpSourceFile(val path: String, private val text: CharSequence, val script: PhpScript = PhpScript.parse(text)) {
  /** The line and the column of [offset], from 0. */
  fun position(offset: Int): Pair<Int, Int> {
    val before = text.subSequence(0, offset.coerceAtMost(text.length))
    return before.count { it == '\n' } to before.length - 1 - before.lastIndexOf('\n')
  }
}

/**
 * A path that an `include` can name. [ANY] stands for text that the source does not show, and [STAR] for a file name
 * or a part of it (the `*` of `glob`).
 */
@JvmInline
value class PhpPathPattern(val text: String) {
  val isExact: Boolean get() = text.none { it == ANY || it == STAR } && text.startsWith("/")

  /** The last part of the path in lower case, or `null` when the source shows only a part of it. */
  val fileName: String? get() = text.substringAfterLast('/').lowercase().takeIf { name -> name.isNotEmpty() && name.none { it == ANY || it == STAR } }

  /**
   * `true` when the pattern has a full directory name or a full file name next to its unknown parts. Without one, the
   * pattern is for example the `"$class.php"` of a class loader, and it would match all the files.
   */
  val isSpecific: Boolean
    get() = isExact || text.split('/').any { part -> part.any(Char::isLetterOrDigit) && part.none { it == ANY || it == STAR } }

  /** Returns `true` when the pattern names the file [path]. A pattern without a known start matches the end of the path. */
  fun matches(path: String): Boolean {
    if (!isSpecific) return false
    val regex = buildString {
      for (c in text.trimStart(ANY)) when (c) {
        ANY -> append(".*")
        STAR -> append("[^/]*")
        else -> append(Regex.escape(c.toString()))
      }
    }
    val full = if (text.startsWith("/")) regex else if (text.trimStart(ANY).startsWith("/")) ".*$regex" else "(?:.*/)?$regex"
    return Regex(full).matches(path)
  }

  companion object {
    const val ANY: Char = '\u0001'
    const val STAR: Char = '\u0002'
    val UNKNOWN: PhpPathPattern = PhpPathPattern(ANY.toString())
  }
}

/**
 * Calculates the paths of the includes of a file: literals, `__DIR__`, `dirname()`, constants, variables, `sprintf()`,
 * and loops over `glob()`, arrays and directory iterators.
 *
 * [constant] finds the file that defines a constant.
 */
class PhpIncludePaths(private val constant: (name: String) -> PhpSourceFile? = { null }) {
  fun of(file: PhpSourceFile, scope: PhpScope, include: PhpInclude): List<PhpPathPattern> =
    path(file, scope, include.from, include.to, include.offset, 0).map { pattern ->
      // PHP looks for a relative path in the include path, the directory of the file and the working directory.
      PhpPathPattern(normalize(pattern.removePrefix("./")))
    }.distinct()

  /**
   * Returns the text literal at [offset] and the possible paths of its expression: the path of an include, or the parts that a
   * `.` joins around the literal.
   */
  fun at(file: PhpSourceFile, offset: Int): Pair<PhpToken, List<PhpPathPattern>>? {
    val script = file.script
    val tokens = script.tokens
    val index = tokens.indexOfFirst { it.kind == PhpTokenKind.STRING && offset > it.start && offset < it.end }
    val literal = tokens.getOrNull(index)?.takeIf { !it.text.startsWith("<<<") && it.text.length > 2 } ?: return null
    for (scope in script.scopes) scope.includes.firstOrNull { index in it.from until it.to }?.let { return literal to of(file, scope, it) }
    val (from, to) = concatenation(script, index)
    // The expression has the scope that uses one of its variables.
    val range = tokens[from].start until tokens[to - 1].end
    val scope = script.scopes.firstOrNull { scope -> scope.uses.any { it.second in range } } ?: script.top
    val paths = path(file, scope, from, to, tokens[from].start, 0).map { PhpPathPattern(normalize(it.removePrefix("./"))) }.distinct()
    return (literal to paths).takeIf { paths.any { it.text.contains('/') || it.text.contains('.') } }
  }

  /** The tokens of `a . b . c` around the token [index], the end exclusive. */
  private fun concatenation(script: PhpScript, index: Int): Pair<Int, Int> {
    val tokens = script.tokens
    var from = index
    while (from >= 2 && tokens[from - 1].isOperator(".")) {
      var start = from - 2
      if (tokens[start].isOperator(")")) {
        start = (start downTo 0).firstOrNull { tokens[it].isOperator("(") && script.closing(it) == from - 2 } ?: break
        if (start > 0 && tokens[start - 1].kind == PhpTokenKind.NAME) start--
      }
      from = start
    }
    var to = index + 1
    while (to < tokens.size - 1 && tokens[to].isOperator(".")) {
      to++
      if (tokens.getOrNull(to + 1)?.isOperator("(") == true) to++
      to = (if (tokens[to].isOperator("(")) script.closing(to) else to) + 1
    }
    return from to minOf(to, tokens.size)
  }

  /** The possible texts of the expression from the token [from] to the token [to] (exclusive). */
  private fun path(file: PhpSourceFile, scope: PhpScope, from: Int, to: Int, offset: Int, depth: Int): List<String> {
    if (depth > MAX_DEPTH || from >= to) return listOf(ANY)
    val tokens = file.script.tokens
    var result = listOf("")
    var start = from
    while (start < to) {
      var end = start
      while (end < to && !tokens[end].isOperator(".")) {
        if (tokens[end].isOperator("(") || tokens[end].isOperator("[")) end = file.script.closing(end)
        end++
      }
      end = minOf(end, to)
      val part = part(file, scope, start, end, offset, depth)
      result = result.flatMap { head -> part.map { head + it } }.take(MAX_PATHS)
      start = end + 1
    }
    return result
  }

  private fun part(file: PhpSourceFile, scope: PhpScope, from: Int, to: Int, offset: Int, depth: Int): List<String> {
    val script = file.script
    val tokens = script.tokens
    if (from >= to) return listOf(ANY)
    val first = tokens[from]
    if (first.isOperator("(")) {
      val close = script.closing(from)
      // `(string) $x` is a cast.
      if (close == from + 2 && tokens[from + 1].isName("string") && close + 1 < to) return part(file, scope, close + 1, to, offset, depth)
      return if (close == to - 1) path(file, scope, from + 1, close, offset, depth + 1) else listOf(ANY)
    }
    if (first.kind == PhpTokenKind.STRING && to == from + 1) return string(file, scope, first, offset, depth)
    if (first.kind == PhpTokenKind.VARIABLE) {
      val value = variable(file, scope, first.text.drop(1), offset, depth)
      if (to == from + 1) return value
      // A file of a directory iterator.
      if (tokens[from + 1].isOperator("->") && to == from + 5) when (tokens[from + 2].text.lowercase()) {
        "getpathname", "getrealpath" -> return value
        "getfilename", "getbasename" -> return value.map { it.substringAfterLast('/') }
      }
      return listOf(ANY)
    }
    if (first.kind != PhpTokenKind.NAME) return listOf(ANY)
    val name = first.text.trimStart('\\')
    if (to == from + 1) return when (name) {
      "__DIR__" -> listOf(file.path.substringBeforeLast('/'))
      "__FILE__" -> listOf(file.path)
      "DIRECTORY_SEPARATOR" -> listOf("/")
      else -> constant(file, name.substringAfterLast('\\'), depth)
    }
    if (!tokens[from + 1].isOperator("(") || script.closing(from + 1) != to - 1) return listOf(ANY)
    val arguments = script.elements(from + 1, to - 1)
    val argument = arguments.firstOrNull() ?: return listOf(ANY)
    fun value() = path(file, scope, argument.from, argument.to, offset, depth + 1)
    return when (name.lowercase()) {
      "dirname" -> {
        val levels = arguments.getOrNull(1)?.let { tokens[it.from].text.toIntOrNull() } ?: 1
        value().map { path -> (1..levels).fold(normalize(path)) { it, _ -> parent(it) } }
      }
      "realpath", "rtrim", "ltrim", "trim", "strval" -> value().map { if (name.equals("rtrim", ignoreCase = true)) it.trimEnd('/') else it }
      "basename" -> value().map { it.substringAfterLast('/') }
      "sprintf" -> value().map { PLACEHOLDER.replace(it, ANY) }
      // A helper of a framework, for example base_path('routes/web.php').
      else -> if (name.endsWith("path", ignoreCase = true)) value().map { "$ANY/" + it.trimStart('/') } else listOf(ANY)
    }
  }

  private fun parent(path: String): String {
    val last = path.substringAfterLast('/')
    return if (last.contains(PhpPathPattern.ANY) || !path.contains('/')) ANY else path.substringBeforeLast('/')
  }

  private fun constant(file: PhpSourceFile, name: String, depth: Int): List<String> {
    if (depth > MAX_DEPTH) return listOf(ANY)
    val owner = if (name in file.script.constants) file else constant(name) ?: return listOf(ANY)
    val value = owner.script.constants[name] ?: return listOf(ANY)
    return path(owner, owner.script.top, value.from, value.to, owner.script.tokens[value.from].start, depth + 1)
  }

  private fun variable(file: PhpSourceFile, scope: PhpScope, name: String, offset: Int, depth: Int): List<String> {
    if (depth > MAX_DEPTH) return listOf(ANY)
    val definition = scope.definitions.lastOrNull { it.name == name && it.offset < offset } ?: return listOf(ANY)
    return when (val value = definition.value) {
      is PhpValue.Expression -> path(file, scope, value.from, value.to, definition.offset, depth + 1)
      is PhpValue.Element -> iterable(file, scope, value.from, value.to, definition.offset, depth + 1)
      PhpValue.Captured -> scope.parent?.let { variable(file, it, name, offset, depth + 1) } ?: listOf(ANY)
      is PhpValue.Declared, PhpValue.Unknown -> listOf(ANY)
    }
  }

  /** The possible elements of the iterable from the token [from] to the token [to] (exclusive). */
  private fun iterable(file: PhpSourceFile, scope: PhpScope, from: Int, to: Int, offset: Int, depth: Int): List<String> {
    val script = file.script
    val tokens = script.tokens
    if (depth > MAX_DEPTH || from >= to) return listOf(ANY)
    val first = tokens[from]
    if (first.isOperator("[") && script.closing(from) == to - 1)
      return script.elements(from, to - 1).flatMap { path(file, scope, it.from, it.to, offset, depth + 1) }.take(MAX_PATHS)
    if (first.kind == PhpTokenKind.VARIABLE && to == from + 1) {
      val definition = scope.definitions.lastOrNull { it.name == first.text.drop(1) && it.offset < offset }
      val value = definition?.value as? PhpValue.Expression ?: return listOf(ANY)
      return iterable(file, scope, value.from, value.to, definition.offset, depth + 1)
    }
    val call = if (first.isName("new")) from + 1 else from
    if (tokens.getOrNull(call)?.kind != PhpTokenKind.NAME || tokens.getOrNull(call + 1)?.isOperator("(") != true || script.closing(call + 1) != to - 1) return listOf(ANY)
    val arguments = script.elements(call + 1, to - 1)
    val argument = arguments.firstOrNull() ?: return listOf(ANY)
    fun value() = path(file, scope, argument.from, argument.to, offset, depth + 1)
    return when (tokens[call].text.substringAfterLast('\\').lowercase()) {
      "glob" -> value().flatMap(::glob)
      "scandir" -> listOf(STAR)
      "directoryiterator", "filesystemiterator", "globiterator" -> value().flatMap { if (it.contains('*')) glob(it) else listOf("${it.trimEnd('/')}/$STAR") }
      "recursivedirectoryiterator" -> value().map { "${it.trimEnd('/')}/$ANY" }
      "recursiveiteratoriterator", "regexiterator", "callbackfilteriterator", "iterator_to_array", "array_filter", "array_values", "array_reverse", "array_unique" ->
        iterable(file, scope, argument.from, argument.to, offset, depth + 1)
      "array", "array_merge" -> arguments.flatMap {
        if (tokens[call].isName("array")) path(file, scope, it.from, it.to, offset, depth + 1) else iterable(file, scope, it.from, it.to, offset, depth + 1)
      }.take(MAX_PATHS)
      else -> listOf(ANY)
    }
  }

  /** The text of a string. An interpolated variable gives its value, and all the other interpolations give [ANY]. */
  private fun string(file: PhpSourceFile, scope: PhpScope, token: PhpToken, offset: Int, depth: Int): List<String> {
    val text = token.text
    if (text.startsWith("<<<") || text.length < 2) return listOf(ANY)
    val body = text.substring(1, text.length - 1)
    if (text[0] == '\'') return listOf(body.replace("\\\\", "/").replace("\\'", "'"))
    var result = listOf("")
    var last = 0
    for (match in INTERPOLATION.findAll(body)) {
      val literal = body.substring(last, match.range.first)
      val name = match.groupValues[1].ifEmpty { match.groupValues[2] }
      val values = if (name.isEmpty()) listOf(ANY) else variable(file, scope, name, offset, depth + 1)
      result = result.flatMap { head -> values.map { head + literal + it } }.take(MAX_PATHS)
      last = match.range.last + 1
    }
    return result.map { it + body.substring(last).replace("\\\\", "/") }
  }

  /** Changes the `*`, `?`, `[...]` and `{a,b}` of a `glob` pattern. */
  private fun glob(pattern: String): List<String> {
    val braces = BRACES.find(pattern)
    if (braces != null) return braces.groupValues[1].split(',').flatMap { glob(pattern.replaceRange(braces.range, it)) }.take(MAX_PATHS)
    return listOf(GLOB_WILDCARD.replace(pattern, STAR))
  }

  companion object {
    private const val ANY = PhpPathPattern.ANY.toString()
    private const val STAR = PhpPathPattern.STAR.toString()
    private const val MAX_DEPTH = 12
    private const val MAX_PATHS = 64
    private val PLACEHOLDER = Regex("""%[-+0-9.$']*[a-zA-Z]""")
    private val INTERPOLATION = Regex("""\{\$(\w+)}|\$(\w+)(?![\w\[]|->)|\$\w+(?:\[[^\]]*]|->\w+)|\{\$[^}]*}|\$\{[^}]*}""")
    private val BRACES = Regex("""\{([^{}]*)}""")
    private val GLOB_WILDCARD = Regex("""[*?]+|\[[^\]/]*]""")

    /** Removes the empty and the `.` parts, and removes a `..` together with the directory before it. */
    fun normalize(path: String): String {
      val result = ArrayDeque<String>()
      for (part in path.split('/')) when {
        part == "." || part.isEmpty() -> Unit
        part == ".." && result.lastOrNull()?.let { it != ".." && !it.contains(PhpPathPattern.ANY) } == true -> result.removeLast()
        part == ".." -> { result.clear(); result.addLast(ANY) }
        else -> result.addLast(part)
      }
      return (if (path.startsWith("/")) "/" else "") + result.joinToString("/")
    }
  }
}
