package dev.restudio.php.include

/** Where a variable gets its value. */
sealed interface PhpValue {
  /** The tokens from [from] to [to] (exclusive) give the value. */
  data class Expression(val from: Int, val to: Int) : PhpValue

  /** The variable is an element of the iterable from [from] to [to] (exclusive), in a `foreach`. */
  data class Element(val from: Int, val to: Int) : PhpValue

  /** The source declares the type, with full class names. */
  data class Declared(val type: String) : PhpValue

  /** A closure takes the variable from the scope around it. */
  data object Captured : PhpValue

  data object Unknown : PhpValue
}

/** A place that gives a value to the variable [name] (without `$`). [offset] is the place of the variable in the file. */
data class PhpDefinition(val name: String, val offset: Int, val value: PhpValue)

/** An `include` or `require`. The tokens from [from] to [to] (exclusive) give the path. */
data class PhpInclude(val offset: Int, val from: Int, val to: Int)

/** The variables of a function, or of the file outside the functions ([parent] is `null`). */
class PhpScope(val parent: PhpScope?, val isFunction: Boolean, val thisClass: String?) {
  val definitions: MutableList<PhpDefinition> = mutableListOf()
  val includes: MutableList<PhpInclude> = mutableListOf()

  /** The places where the scope uses a variable: the name without `$`, and the offset. */
  val uses: MutableList<Pair<String, Int>> = mutableListOf()

  /** The offset of the first call that makes variables with names that the source does not show (`extract`, `$$name`). */
  var dynamicFrom: Int? = null
}

/**
 * The facts of a PHP file that the include analysis needs: the scopes with their variables and includes, the
 * constants, and the names of the classes. It works without a parser, so it also accepts incomplete code.
 */
class PhpScript private constructor(val tokens: List<PhpToken>) {
  /** The scope of the file outside the functions and the classes. An included file shares this scope with its includer. */
  val top: PhpScope = PhpScope(null, isFunction = false, thisClass = null)
  val scopes: MutableList<PhpScope> = mutableListOf(top)

  /** The constants of `define('NAME', ...)` and `const NAME = ...` outside the classes. */
  val constants: MutableMap<String, PhpValue.Expression> = mutableMapOf()

  /** The value of the first `return` outside the functions. `$x = require 'file.php'` gets it. */
  var returned: PhpValue.Expression? = null
    private set

  /** The end offset of the `declare` and `namespace` statements at the start of the file, or 0. */
  var headerEnd: Int = 0
    private set

  private var namespace = ""
  private val imports = mutableMapOf<String, String>()

  /** Returns the full name of the class [name], with a `\` at the start. */
  fun className(name: String): String {
    if (name.startsWith("\\")) return name
    if (name.startsWith("namespace\\", ignoreCase = true)) return qualified(name.substringAfter('\\'))
    val first = name.substringBefore('\\')
    val imported = imports[first.lowercase()] ?: return qualified(name)
    return "\\" + imported + name.removePrefix(first)
  }

  private fun qualified(name: String) = if (namespace.isEmpty()) "\\$name" else "\\$namespace\\$name"

  /** Returns [type] (a PHPDoc or a PHP type) with the full names of its classes. */
  fun typeName(type: String): String = TYPE_NAME.replace(type) { match ->
    val name = match.value
    // A `$this`, a key of an array shape and a name with a hyphen (`non-empty-string`) are not classes.
    val before = type.getOrNull(match.range.first - 1)
    val after = type.getOrNull(match.range.last + 1)
    if (name.lowercase() in BUILT_IN_TYPES || before == '$' || before == '-' || after == '-' || after == ':') name else className(name)
  }

  /** The token that ends the bracket pair that [open] starts, or the last token. */
  fun closing(open: Int): Int {
    var depth = 0
    for (i in open until tokens.size) {
      if (tokens[i].kind != PhpTokenKind.OPERATOR) continue
      when (tokens[i].text) {
        "(", "[", "{" -> depth++
        ")", "]", "}" -> if (--depth <= 0) return i
      }
    }
    return tokens.size
  }

  /** The end of the expression that starts at [from]: the first `,`, `;`, `?>` or closing bracket that is not in brackets. */
  fun expressionEnd(from: Int, limit: Int = tokens.size): Int {
    var i = from
    while (i < limit) {
      val token = tokens[i]
      if (token.kind == PhpTokenKind.CLOSE_TAG) return i
      if (token.kind == PhpTokenKind.OPERATOR) {
        when (token.text) {
          ",", ";", ")", "]", "}" -> return i
          "(", "[", "{" -> i = closing(i)
        }
      }
      i++
    }
    return limit
  }

  /** The elements between the brackets at [open] and [close], without the keys of an array and without empty elements. */
  fun elements(open: Int, close: Int): List<PhpValue.Expression> {
    val result = mutableListOf<PhpValue.Expression>()
    var from = open + 1
    while (from < close) {
      val to = expressionEnd(from, close)
      val arrow = (from until to).firstOrNull { tokens[it].isOperator("=>") && depthZero(from, it) }
      if (to > from) result += PhpValue.Expression(if (arrow == null) from else arrow + 1, to)
      from = to + 1
    }
    return result
  }

  private fun depthZero(from: Int, to: Int): Boolean {
    var depth = 0
    for (i in from until to) {
      if (tokens[i].kind != PhpTokenKind.OPERATOR) continue
      if (tokens[i].text in OPENING) depth++ else if (tokens[i].text in CLOSING) depth--
    }
    return depth == 0
  }

  private fun opening(close: Int): Int {
    var depth = 0
    for (i in close downTo 0) {
      if (tokens[i].kind != PhpTokenKind.OPERATOR) continue
      if (tokens[i].text in CLOSING) depth++ else if (tokens[i].text in OPENING && --depth <= 0) return i
    }
    return 0
  }

  private fun operator(index: Int, value: String) = tokens.getOrNull(index)?.isOperator(value) == true

  /** Reads the tokens one time and fills the scopes. */
  private fun read() {
    // A `{` adds an entry, and its `}` removes the entry. An entry holds the scope and the class of its block.
    class Block(val scope: PhpScope?, val className: String?)

    val blocks = ArrayDeque(listOf(Block(top, null)))
    val bodies = mutableMapOf<Int, Block>()
    var doc: PhpToken? = null
    var i = 0
    while (i < tokens.size) {
      val token = tokens[i]
      val block = blocks.last()
      val scope = block.scope
      val previous = tokens.getOrNull(i - 1)
      val member = previous != null && (previous.isOperator("->") || previous.isOperator("?->") || previous.isOperator("::"))
      val lastDoc = doc
      if (token.kind != PhpTokenKind.DOC) doc = null
      when {
        token.kind == PhpTokenKind.DOC -> {
          doc = token
          if (scope != null) documentedVariables(token).forEach { (name, type) ->
            // A comment before `$x = ...` gives the type of that assignment. See the assignment below.
            val next = tokens.getOrNull(i + 1)
            if (next?.text != "$$name" || !operator(i + 2, "=")) scope.definitions += PhpDefinition(name, token.start + token.text.indexOf("$$name"), PhpValue.Declared(type))
          }
        }
        token.isOperator("{") -> blocks.addLast(bodies.remove(i) ?: block)
        token.isOperator("}") -> if (blocks.size > 1) blocks.removeLast()
        token.kind == PhpTokenKind.NAME && !member -> when (token.text.lowercase()) {
          "namespace" -> if (scope === top && !operator(i + 1, "\\")) {
            namespace = tokens.getOrNull(i + 1)?.takeIf { it.kind == PhpTokenKind.NAME }?.text.orEmpty()
            imports.clear()
            val end = (i + 1 until tokens.size).firstOrNull { tokens[it].isOperator(";") || tokens[it].isOperator("{") }
            if (end != null) {
              headerEnd = tokens[end].end
              if (tokens[end].isOperator("{")) bodies[end] = Block(top, null)
              i = end - 1
            }
          }
          "declare" -> if (scope === top && operator(i + 1, "(")) {
            val end = closing(i + 1) + 1
            if (operator(end, ";")) headerEnd = tokens[end].end
            i = end - 1
          }
          "use" -> if (scope === top && blocks.size <= 2) i = readImports(i + 1) - 1
          "class", "interface", "trait", "enum" -> {
            val name = tokens.getOrNull(i + 1)?.takeIf { it.kind == PhpTokenKind.NAME && !it.isName("extends", "implements") }?.text
            classBody(i + 1)?.let { bodies[it] = Block(null, name?.let(::className) ?: "object") }
          }
          "function" -> readFunction(i, scope, block.className)?.let { (body, function) ->
            bodies[body] = Block(function, null)
            i = body - 1
          }
          "const" -> if (scope === top && operator(i + 2, "=")) constants[tokens[i + 1].text] = PhpValue.Expression(i + 3, expressionEnd(i + 3))
          "define" -> if (operator(i + 1, "(")) {
            val arguments = elements(i + 1, closing(i + 1))
            val name = arguments.firstOrNull()?.let { tokens[it.from] }?.takeIf { it.kind == PhpTokenKind.STRING }?.text?.trim('"', '\'')
            if (name != null && arguments.size > 1) constants[name] = arguments[1]
          }
          "include", "include_once", "require", "require_once" -> if (scope != null) scope.includes += PhpInclude(token.start, i + 1, expressionEnd(i + 1))
          "return" -> if (scope === top && returned == null) returned = PhpValue.Expression(i + 1, expressionEnd(i + 1))
          "extract" -> if (scope != null && operator(i + 1, "(") && scope.dynamicFrom == null) scope.dynamicFrom = token.start
          "global", "static" -> {
            var next = i + 1
            while (scope != null && tokens.getOrNull(next)?.kind == PhpTokenKind.VARIABLE) {
              define(scope, next, if (operator(next + 1, "=")) PhpValue.Expression(next + 2, expressionEnd(next + 2)) else PhpValue.Unknown)
              if (operator(next + 1, "=")) break
              if (!operator(next + 1, ",")) break
              next += 2
            }
          }
          "foreach" -> if (scope != null && operator(i + 1, "(")) readForeach(i + 1, scope)
          "catch" -> if (scope != null && operator(i + 1, "(")) {
            val close = closing(i + 1)
            val variable = (i + 2 until close).lastOrNull { tokens[it].kind == PhpTokenKind.VARIABLE }
            if (variable != null) define(scope, variable, PhpValue.Declared(sourceType(i + 2, variable)))
          }
        }
        token.kind == PhpTokenKind.VARIABLE && scope != null && previous?.isOperator("::") != true -> {
          val name = token.text.drop(1)
          scope.uses += name to token.start
          if (previous?.isOperator("$") == true && operator(i + 1, "=")) scope.dynamicFrom = scope.dynamicFrom ?: token.start
          if (!member && (operator(i + 1, "=") || operator(i + 1, "??="))) {
            val declared = lastDoc?.let { documentedVariables(it, name)[name] }
            val from = if (operator(i + 2, "&")) i + 3 else i + 2
            define(scope, i, if (declared != null) PhpValue.Declared(declared) else PhpValue.Expression(from, expressionEnd(from)))
          }
        }
        token.isOperator("=") && scope != null && (previous?.isOperator("]") == true || previous?.isOperator(")") == true) -> {
          val open = opening(i - 1)
          val before = tokens.getOrNull(open - 1)
          val list = if (previous.isOperator(")")) before?.isName("list") == true
          else before == null || !(before.kind == PhpTokenKind.VARIABLE || before.kind == PhpTokenKind.NAME || before.text in CLOSING)
          if (list) (open until i).filter { tokens[it].kind == PhpTokenKind.VARIABLE }.forEach { define(scope, it, PhpValue.Unknown) }
          // `$list['key'] = ...` makes the array when the variable has no value.
          else if (before?.kind == PhpTokenKind.VARIABLE && tokens.getOrNull(open - 2)?.isOperator("::") != true && previous.isOperator("]") &&
            scope.definitions.none { it.name == before.text.drop(1) }) define(scope, open - 1, PhpValue.Declared("array"))
        }
      }
      i++
    }
  }

  private fun define(scope: PhpScope, variable: Int, value: PhpValue) {
    scope.definitions += PhpDefinition(tokens[variable].text.drop(1), tokens[variable].start, value)
  }

  /** The type in the source from the token [from] to the token [to] (exclusive), with full class names, or `mixed`. */
  private fun sourceType(from: Int, to: Int): String {
    val parts = tokens.subList(from, to).filter { it.kind == PhpTokenKind.NAME || it.text == "|" || it.text == "?" || it.text == "&" }
      .filterNot { it.isName("public", "protected", "private", "readonly", "final") }
    // The `&` before the variable is a reference, not a part of the type.
    val type = parts.joinToString("") { it.text }.removeSuffix("&")
    return if (type.isEmpty()) "mixed" else typeName(type)
  }

  private fun documentedVariables(doc: PhpToken, unnamed: String? = null): Map<String, String> =
    VAR_TAG.findAll(doc.text).mapNotNull { match ->
      val name = match.groupValues[2].ifEmpty { unnamed } ?: return@mapNotNull null
      name to typeName(match.groupValues[1])
    }.toMap()

  private fun classBody(from: Int): Int? {
    var i = from
    while (i < tokens.size) {
      if (operator(i, "(")) i = closing(i)
      if (operator(i, "{")) return i
      if (operator(i, ";")) return null
      i++
    }
    return null
  }

  /** Reads the header of the function at [keyword]. Returns the `{` of its body and its scope. */
  private fun readFunction(keyword: Int, outer: PhpScope?, className: String?): Pair<Int, PhpScope>? {
    val open = (keyword + 1..keyword + 3).firstOrNull { operator(it, "(") } ?: return null
    val close = closing(open)
    val isClosure = outer != null && tokens[open - 1].let { it.isName("function") || it.isOperator("&") }
    val isStatic = tokens.subList(maxOf(0, keyword - 3), keyword).any { it.isName("static") }
    val function = PhpScope(outer, isFunction = true, thisClass = if (isStatic) null else className ?: outer?.thisClass?.takeIf { isClosure })
    var start = open + 1
    while (start < close) {
      val end = expressionEnd(start, close)
      val variable = (start until end).firstOrNull { tokens[it].kind == PhpTokenKind.VARIABLE }
      if (variable != null) define(function, variable, PhpValue.Declared(sourceType(start, variable).let { if (operator(variable - 1, "...")) "array" else it }))
      start = end + 1
    }
    var i = close + 1
    if (tokens.getOrNull(i)?.isName("use") == true && operator(i + 1, "(")) {
      val end = closing(i + 1)
      for (variable in i + 2 until end) {
        if (tokens[variable].kind != PhpTokenKind.VARIABLE) continue
        outer?.uses?.add(tokens[variable].text.drop(1) to tokens[variable].start)
        define(function, variable, PhpValue.Captured)
      }
      i = end + 1
    }
    while (i < tokens.size && !operator(i, "{") && !operator(i, ";")) i++
    if (!operator(i, "{")) return null
    scopes += function
    return i to function
  }

  private fun readForeach(open: Int, scope: PhpScope) {
    val close = closing(open)
    val keyword = (open + 1 until close).firstOrNull { tokens[it].isName("as") && depthZero(open + 1, it) } ?: return
    val variables = (keyword + 1 until close).filter { tokens[it].kind == PhpTokenKind.VARIABLE }
    val plain = !operator(keyword + 1, "[") && variables.size <= 2
    for (variable in variables) {
      val isValue = plain && variable == variables.last()
      define(scope, variable, if (isValue) PhpValue.Element(open + 1, keyword) else PhpValue.Unknown)
    }
  }

  /** Reads `use A\B as C, D;` and `use A\{B, C as D};` from the token [from]. Returns the index after the statement. */
  private fun readImports(from: Int): Int {
    val end = (from until tokens.size).firstOrNull { tokens[it].isOperator(";") } ?: return from
    if (tokens[from].isName("function", "const")) return end
    var prefix = ""
    var i = from
    while (i < end) {
      val token = tokens[i]
      if (token.isOperator("{")) prefix = tokens[i - 1].text.let { if (it == "\\") tokens[i - 2].text else it }.trim('\\') + "\\"
      if (token.kind == PhpTokenKind.NAME) {
        val name = prefix + token.text.trim('\\')
        val alias = if (tokens[i + 1].isName("as")) tokens.getOrNull(i + 2)?.text else null
        imports[(alias ?: name.substringAfterLast('\\')).lowercase()] = name
        if (alias != null) i += 2
      }
      i++
    }
    return end
  }

  companion object {
    fun parse(text: CharSequence): PhpScript = PhpScript(PhpLexer.tokenize(text)).apply { read() }

    private val OPENING = setOf("(", "[", "{")
    private val CLOSING = setOf(")", "]", "}")
    private val VAR_TAG = Regex("""@var\s+([^\s$*]+(?:<[^>\n]*>)?)(?:\s+\$(\w+))?""")
    private val TYPE_NAME = Regex("""\\?[A-Za-z_\x80-\uFFFF][\w\x80-\uFFFF]*(?:\\[\w\x80-\uFFFF]+)*""")
    private val BUILT_IN_TYPES = setOf(
      "int", "integer", "float", "double", "string", "bool", "boolean", "array", "iterable", "callable", "object", "mixed", "null", "void",
      "never", "true", "false", "self", "static", "parent", "resource", "list", "scalar", "numeric", "number", "key", "value", "of",
      "non", "empty", "positive", "negative", "class", "closed", "literal", "this",
    )
  }
}
