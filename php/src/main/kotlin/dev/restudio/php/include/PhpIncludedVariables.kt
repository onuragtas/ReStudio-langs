package dev.restudio.php.include

/**
 * A variable that a file gets from the file that includes it. The variable gets its value at [line] and [character] of
 * the file [path], from 0.
 *
 * [declaration] is a PHP statement that gives the variable its type. It has full class names, so it is correct in
 * each file. [declaresOthers] is `true` when the declaration also declares a variable that its value needs.
 */
data class IncludedVariable(
  val name: String,
  val path: String,
  val line: Int,
  val character: Int,
  val declaration: String,
  val declaresOthers: Boolean = false,
)

/**
 * The variables that a file gets from its includers. [dynamicSource] is set when an includer makes variables whose names the
 * source does not show, for example `extract($data)` before it includes a view. Then each variable can exist.
 */
data class IncludedScope(val variables: Map<String, IncludedVariable>, val dynamicSource: IncludedVariable? = null) {
  companion object {
    val EMPTY: IncludedScope = IncludedScope(emptyMap())
  }
}

/** Gives the files of a project to [PhpIncludedVariables]. */
interface PhpProjectFiles {
  /** The file [path], or `null` when it is missing or too large. */
  fun file(path: String): PhpSourceFile?

  /** The files that can include a file with the name of [path]. */
  fun possibleIncluders(path: String): Collection<PhpSourceFile>

  /** A file that defines the constant [name]. */
  fun constant(name: String): PhpSourceFile?
}

/**
 * Finds the variables that an included PHP file gets from its includers.
 *
 * PHP gives an included file all the variables of the place that includes it: the variables of the file, or of the
 * function around the `include`. A variable also goes through more than one file: `index.php` makes `$app` and
 * includes `routes.php`, and `routes.php` includes `routes/orders.php`.
 */
class PhpIncludedVariables(private val files: PhpProjectFiles) {
  private val paths = PhpIncludePaths(files::constant)
  private var searches = 0

  /** The variables that the file [path] gets from all its includers. The first includer that knows a type wins. */
  fun availableIn(path: String): IncludedScope {
    searches = 0
    return available(path, emptySet())
  }

  private class Environment(val variables: LinkedHashMap<String, Source> = LinkedHashMap(), var dynamic: Source? = null) {
    fun add(other: Environment) {
      variables.putAll(other.variables)
      dynamic = dynamic ?: other.dynamic
    }
  }

  /** A PHP expression. [before] has the statements that must come before it: the variables with a declared type in [text]. */
  private data class Value(val text: String, val before: String = "")

  /** A variable with its value: a PHP expression or a PHPDoc type. `null` for both means an unknown type. */
  private class Source(val file: PhpSourceFile, val offset: Int, val expression: Value? = null, val type: String? = null) {
    val isTyped: Boolean get() = expression != null || type != null

    fun variable(name: String): IncludedVariable {
      val (line, character) = file.position(offset)
      return IncludedVariable(name, file.path, line, character, when {
        name == "this" -> "/** @var ${type ?: "object"} \$this */;"
        expression != null -> "${expression.before}\$$name = ${expression.text};"
        else -> "/** @var ${type ?: "mixed"} \$$name */ \$$name = null;"
      }, declaresOthers = !expression?.before.isNullOrEmpty())
    }
  }

  private fun available(path: String, visited: Set<String>): IncludedScope {
    val environment = inherited(path, visited)
    return IncludedScope(environment.variables.mapValues { (name, source) -> source.variable(name) }, environment.dynamic?.variable(""))
  }

  /** The variables from the includers of [path]. [visited] has the files that this search already goes through. */
  private fun inherited(path: String, visited: Set<String>): Environment {
    val result = Environment()
    // An old project can have many files that include each other. The limit keeps the search short there.
    if (path in visited || visited.size >= MAX_DEPTH || ++searches > MAX_SEARCHES) return result
    for (includer in files.possibleIncluders(path).sortedWith(compareBy({ distance(it.path, path) }, { it.path }))) {
      if (includer.path == path) continue
      for (scope in includer.script.scopes) for (include in scope.includes) {
        if (paths.of(includer, scope, include).none { it.matches(path) }) continue
        val environment = at(includer, scope, include.offset, visited + path)
        for ((name, source) in environment.variables) {
          val known = result.variables[name]
          if (known == null || !known.isTyped && source.isTyped) result.variables[name] = source
        }
        result.dynamic = result.dynamic ?: environment.dynamic
      }
    }
    return result
  }

  /** The variables at [offset] in [scope] of [file]. */
  private fun at(file: PhpSourceFile, scope: PhpScope, offset: Int, visited: Set<String>): Environment {
    val result = Environment()
    if (!scope.isFunction) result.add(inherited(file.path, visited))
    scope.thisClass?.let { result.variables["this"] = Source(file, 0, type = it) }
    // The definitions and the includes in the order of the source.
    val steps = scope.definitions.filter { it.offset < offset }.map { it.offset to { define(file, scope, it, result, visited) } } +
      scope.includes.filter { it.offset < offset }.map { it.offset to { exports(file, scope, it, result, visited) } }
    steps.sortedBy { it.first }.forEach { it.second() }
    scope.dynamicFrom?.takeIf { it < offset }?.let { result.dynamic = result.dynamic ?: Source(file, it) }
    return result
  }

  private fun define(file: PhpSourceFile, scope: PhpScope, definition: PhpDefinition, environment: Environment, visited: Set<String>) {
    val source = when (val value = definition.value) {
      is PhpValue.Declared -> Source(file, definition.offset, type = value.type)
      is PhpValue.Expression -> Source(file, definition.offset, expression = expression(file, scope, value, environment, visited, 0))
      PhpValue.Captured -> {
        val outer = scope.parent?.let { at(file, it, definition.offset, visited).variables[definition.name] }
        outer ?: Source(file, definition.offset)
      }
      is PhpValue.Element, PhpValue.Unknown -> Source(file, definition.offset)
    }
    // A second value with an unknown type, for example `$app = $app ?? null`, keeps the known type.
    if (source.isTyped || environment.variables[definition.name]?.isTyped != true) environment.variables[definition.name] = source
  }

  /** Adds the variables that the included file leaves in [environment], for example a `bootstrap.php` that makes `$app`. */
  private fun exports(file: PhpSourceFile, scope: PhpScope, include: PhpInclude, environment: Environment, visited: Set<String>) {
    if (visited.size >= MAX_DEPTH) return
    for (included in targets(file, scope, include)) {
      if (included.path in visited || included.path == file.path) continue
      val top = included.script.top
      for (nested in top.includes) exports(included, top, nested, environment, visited + included.path + file.path)
      for (definition in top.definitions) define(included, top, definition, environment, visited + included.path + file.path)
      top.dynamicFrom?.let { environment.dynamic = environment.dynamic ?: Source(included, it) }
    }
  }

  private fun targets(file: PhpSourceFile, scope: PhpScope, include: PhpInclude): List<PhpSourceFile> =
    paths.of(file, scope, include).mapNotNull { pattern ->
      if (pattern.isExact) files.file(pattern.text)
      // A relative path.
      else if (pattern.text.none { it == PhpPathPattern.ANY || it == PhpPathPattern.STAR }) files.file(PhpIncludePaths.normalize(file.path.substringBeforeLast('/') + "/" + pattern.text))
      else null
    }

  /**
   * Writes the value again with full class names and without arguments: `AppFactory::create($container)` gives
   * `\Slim\Factory\AppFactory::create()`. The language server then finds the type. Returns `null` when the value has
   * a different form. A variable in the value gives its own value, for example `$app->getContainer()`.
   */
  private fun expression(file: PhpSourceFile, scope: PhpScope, value: PhpValue.Expression, environment: Environment, visited: Set<String>, depth: Int): Value? {
    val script = file.script
    val tokens = script.tokens
    val to = value.to
    var i = value.from
    if (i >= to || depth > MAX_DEPTH) return null
    var head: String
    var before = ""
    val first = tokens[i]
    fun call(open: Int): Int? = if (open < to && tokens[open].isOperator("(")) script.closing(open) + 1 else null
    when {
      first.isOperator("(") -> {
        val close = script.closing(i)
        val inner = expression(file, scope, PhpValue.Expression(i + 1, close), environment, visited, depth + 1) ?: return null
        head = "(${inner.text})"
        before = inner.before
        i = close + 1
      }
      first.isOperator("[") && script.closing(i) == to - 1 -> return Value("[]")
      first.kind == PhpTokenKind.STRING && to == i + 1 -> return Value("''")
      first.kind == PhpTokenKind.NUMBER && to == i + 1 -> return Value(if (first.text.matches(FLOAT)) "0.0" else "0")
      first.kind == PhpTokenKind.VARIABLE -> {
        val source = environment.variables[first.text.drop(1)] ?: return null
        head = source.expression?.let { "(${it.text})" } ?: first.text
        before = source.expression?.before ?: source.type?.let { "/** @var $it ${first.text} */ ${first.text} = null; " } ?: return null
        i++
        if (i == to) return Value(head, before)
      }
      first.isName("new") -> {
        val name = tokens.getOrNull(i + 1)?.takeIf { i + 1 < to && it.kind == PhpTokenKind.NAME && !it.isName("class", "static", "self", "parent") } ?: return null
        head = "new ${script.className(name.text)}()"
        i = call(i + 2) ?: (i + 2)
        if (i == to) return Value(head, before)
        head = "($head)"
      }
      first.isName("require", "require_once", "include", "include_once") -> {
        val included = targets(file, scope, PhpInclude(first.start, i + 1, to)).singleOrNull() ?: return null
        if (included.path in visited) return null
        val returned = included.script.returned ?: return null
        val inner = Environment()
        for (definition in included.script.top.definitions) define(included, included.script.top, definition, inner, visited + included.path)
        return expression(included, included.script.top, returned, inner, visited + included.path, depth + 1)
      }
      first.isName("true", "false") && to == i + 1 -> return Value("false")
      first.isName("array") && call(i + 1) == to -> return Value("[]")
      first.kind == PhpTokenKind.NAME && i + 3 < to && tokens[i + 1].isOperator("::") && tokens[i + 2].kind == PhpTokenKind.NAME -> {
        if (first.isName("self", "static", "parent")) return null
        head = "${script.className(first.text)}::${tokens[i + 2].text}()"
        i = call(i + 3) ?: return null
      }
      first.kind == PhpTokenKind.NAME && !first.isName("function", "fn", "clone", "static", "match", "isset", "empty") -> {
        head = "${first.text.let { if (it.contains('\\')) script.className(it) else it }}()"
        i = call(i + 1) ?: return null
      }
      else -> return null
    }
    while (i < to) {
      val operator = tokens[i].text
      if (operator != "->" && operator != "?->" && operator != "::") return null
      val member = tokens.getOrNull(i + 1)?.takeIf { i + 1 < to && it.kind == PhpTokenKind.NAME } ?: return null
      val end = call(i + 2)
      if (end == null && operator == "::") return null
      // The result of `$container->get(App::class)` has the type of the argument.
      head += operator + member.text + when {
        end == null -> ""
        // `get(App::class)` has the tokens `App`, `::` and `class`.
        end == i + 7 && tokens[i + 4].isOperator("::") && tokens[i + 5].isName("class") -> "(${script.className(tokens[i + 3].text)}::class)"
        else -> "()"
      }
      i = end ?: (i + 2)
    }
    return Value(head, before)
  }

  companion object {
    private const val MAX_DEPTH = 10
    private const val MAX_SEARCHES = 2_000
    private val FLOAT = Regex("""\d[\d_]*\.\d+.*""")

    /** The number of directories between two files. The includer that is nearest comes first. */
    private fun distance(a: String, b: String): Int {
      val first = a.split('/')
      val second = b.split('/')
      val common = first.zip(second).takeWhile { it.first == it.second }.size
      return first.size + second.size - 2 * common
    }
  }
}
