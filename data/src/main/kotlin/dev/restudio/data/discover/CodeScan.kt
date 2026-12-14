package dev.restudio.data.discover

import dev.restudio.data.model.DataKind

/**
 * Finds the connections in source code of each language: the connection strings, and the calls and the maps with a host,
 * a user and a database.
 */
internal class CodeScan(text: CharSequence, extension: String, private val environment: Map<String, String>) {
  private val tokens = CodeTokens.read(text, extension)
  private val fileKind by lazy { KindWords.onlyOne(text.toString()) }
  /** The index of the closing bracket of each open bracket. */
  private val close = HashMap<Int, Int>()
  /** The bracket around each token, or -1. */
  private val parent = IntArray(tokens.size) { -1 }
  private val constants = HashMap<String, String?>()
  private val found = ArrayList<FoundTarget>()

  private class Pair(val words: List<String>, val value: String?, val start: Int, val end: Int)

  fun run(): List<FoundTarget> {
    if (tokens.none { it.type == TokenType.TEXT }) return emptyList()
    readBrackets()
    val pairs = HashMap<Int, MutableList<Pair>>()
    // The first pass reads the constants, so the second pass can put them into the strings.
    for (i in tokens.indices) assignment(i)?.let { pair ->
      val name = tokens[i - 1].value
      if (pair.value != null) constants[name] = if (constants.getOrDefault(name, pair.value) == pair.value) pair.value else null
    }
    for (i in tokens.indices) (assignment(i) ?: setter(i))?.let { pairs.getOrPut(parent[i]) { ArrayList() } += it }

    for ((block, list) in pairs) {
      val head = if (block < 0) null else headKind(block)
      val outer = if (block < 0) null else outerKind(block)
      val scope = GroupScope(head, outer, fileKind, block >= 0 && tokens[block].value == "(" || block > 0 && tokens[block - 1].isSign("("))
      found += SettingGroups.find(list.map { Setting(it.words, it.value, it.start, it.end) }, scope)
    }
    for (i in tokens.indices) if (tokens[i].type == TokenType.TEXT) literal(i)
    return found.sortedBy { it.start }
  }

  private fun readBrackets() {
    val open = ArrayDeque<Int>()
    for ((i, token) in tokens.withIndex()) {
      parent[i] = open.lastOrNull() ?: -1
      if (token.type != TokenType.SIGN) continue
      when (token.value) {
        "(", "[", "{" -> open.addLast(i)
        ")", "]", "}" -> open.removeLastOrNull()?.let { close[it] = i; parent[i] = parent[it] }
      }
    }
  }

  /** `key = value`, `key: value` and `"key" => value`, when the token at [i] is the sign between them. */
  private fun assignment(i: Int): Pair? {
    val sign = tokens[i]
    if (i == 0 || sign.type != TokenType.SIGN || sign.value !in setOf("=", ":", ":=", "=>")) return null
    var left = tokens[i - 1]
    if (left.isSign("]") && i >= 2) left = tokens[i - 2]
    else if (left.type == TokenType.WORD && i >= 2 && left.value.lowercase() in TYPES) {
      // `host: String = "x"` and the Go form `host string = "x"`.
      val before = tokens[i - 2]
      left = if (before.isSign(":") && i >= 3) tokens[i - 3] else if (before.type == TokenType.WORD && before.value !in DECLARATIONS) before else left
    }
    if (left.type != TokenType.WORD && left.type != TokenType.TEXT) return null
    val value = value(i + 1) ?: return null
    return Pair(KindWords.words(left.value), value.first, value.second.start, value.second.end)
  }

  /** `setUrl("...")`, `.username("...")`, `put("user", "...")` and `define('DB_HOST', '...')`. */
  private fun setter(i: Int): Pair? {
    if (tokens[i].type != TokenType.WORD || i + 2 >= tokens.size || !tokens[i + 1].isSign("(")) return null
    val end = close[i + 1] ?: return null
    val name = tokens[i].value
    if (name.lowercase() in KEY_CALLS) {
      if (tokens[i + 2].type != TokenType.TEXT || i + 4 >= end || !tokens[i + 3].isSign(",")) return null
      val value = value(i + 4) ?: return null
      return Pair(KindWords.words(tokens[i + 2].value), value.first, value.second.start, value.second.end)
    }
    val words = KindWords.words(name).let { if (it.size > 1 && it.first() in setOf("set", "with")) it.drop(1) else it }
    if (words.joinToString("") !in SETTERS || end == i + 2) return null
    val value = value(i + 2) ?: return null
    return Pair(words, value.first, value.second.start, value.second.end)
  }

  /** True when a new line after [token] can start the next statement. After a sign such as `=` the expression goes on. */
  private fun endsStatement(token: Token): Boolean = token.type != TokenType.SIGN || token.value in setOf(")", "]", "}")

  /** The value of the expression at [from], or a null value when only the program knows it. Null when there is no simple expression. */
  private fun value(from: Int): kotlin.Pair<String?, Token>? {
    val parts = ArrayList<Token>()
    var i = from
    while (i < tokens.size && parts.size < 24) {
      val token = tokens[i]
      if (parts.isNotEmpty() && token.line > tokens[i - 1].line && endsStatement(tokens[i - 1]) && !(token.type == TokenType.SIGN && token.value in setOf("||", "??", "?:", "."))) break
      if (token.type == TokenType.SIGN) {
        if (token.value in setOf(",", ";", ")", "]", "}")) break
        if (token.value == "{" || token.value == "[" && parts.isEmpty()) return null
        if (token.value == "(" || token.value == "[") {
          val end = close[i] ?: return null
          if (end - i > 12) return null
          parts += tokens.subList(i, end + 1)
          i = end + 1
          continue
        }
      }
      parts += token
      i++
    }
    if (parts.isEmpty()) return null
    val first = parts.firstOrNull { it.type == TokenType.TEXT } ?: parts.first()
    val literals = parts.filter { it.type == TokenType.TEXT || it.type == TokenType.NUMBER }
    val names = parts.filter { it.type == TokenType.WORD }.map { it.value }
    if (names.any { it.lowercase() in ENVIRONMENT }) {
      val name = parts.firstOrNull { it.type != TokenType.SIGN && ENV_NAME.matches(it.value) } ?: return null to first
      val default = literals.lastOrNull { it !== name }
      return (environment[name.value] ?: default?.let { resolve(it.value) }) to (default ?: name)
    }
    if (parts.any { it.type == TokenType.SIGN && it.value in setOf("+", "%", "==", "->", "=>") }) return null to first
    val only = literals.singleOrNull()
    if (only != null && names.all { it.lowercase() in WRAPPERS }) return resolve(only.value) to only
    if (literals.isEmpty() && parts.last().type == TokenType.WORD && constants[parts.last().value] != null) return constants[parts.last().value] to parts.last()
    return null to first
  }

  private fun resolve(text: String): String = Placeholders.resolve(text, braces = true) { constants[it] ?: environment[it] }

  /** The words before the bracket, for example `redis.NewClient(&redis.Options` or `"mysql" =>`. */
  private fun headKind(block: Int): DataKind? {
    var i = block - 1
    var steps = 0
    while (i >= 0 && steps < 10) {
      val token = tokens[i]
      if (token.type == TokenType.SIGN && token.value in setOf(";", "}", ",", "{", "[", ")")) break
      if (token.type != TokenType.SIGN) KindWords.of(token.value)?.let { return it }
      // The statement before this one is on another line and is not part of the call.
      if (i > 0 && tokens[i - 1].line < token.line && endsStatement(tokens[i - 1])) break
      i--
      steps++
    }
    return null
  }

  private fun outerKind(block: Int): DataKind? {
    var outer = parent[block]
    repeat(3) {
      if (outer < 0) return null
      headKind(outer)?.let { return it }
      outer = parent[outer]
    }
    return null
  }

  private fun literal(i: Int) {
    val token = tokens[i]
    if (found.any { it.start == token.start }) return
    // "postgres://" + host
    if (tokens.getOrNull(i + 1)?.let { it.isSign("+") || it.isSign(".") && tokens.getOrNull(i + 2)?.type != TokenType.WORD } == true) return
    if (tokens.getOrNull(i - 1)?.isSign("+") == true) return
    val text = resolve(token.value)
    val block = parent[i]
    val near = if (block < 0) null else headKind(block) ?: outerKind(block)
    val target = ConnectionText.parse(text, near ?: fileKind)
    if (target != null) {
      arguments(i, target)
      ConnectionText.clean(target)?.let { found += FoundTarget(it, token.start, token.end) }
      return
    }
    if (block >= 0 && tokens[block].isSign("(") && positional(i, block, text)) return
    LiteralNodes.parse(text, near)?.let { nodes ->
      // ["kafka1:9092", "kafka2:9092"] is one cluster.
      val last = found.lastOrNull()
      val previous = tokens.getOrNull(i - 2)
      if (last != null && previous != null && tokens[i - 1].isSign(",") && last.start == previous.start && last.target.kind == nodes.kind) {
        fun text(target: Target) = if (target.port == null) target.host else "${target.host}:${target.port}"
        found[found.lastIndex] = FoundTarget(Target(nodes.kind, text(last.target) + "," + text(nodes)), token.start, token.end)
      }
      else found += FoundTarget(nodes, token.start, token.end)
      return
    }
    if (SQLITE_FILE.containsMatchIn(text) && text.length < 300 && '\n' !in text && (near == DataKind.SQLITE || fileKind == DataKind.SQLITE)) {
      ConnectionText.clean(Target(DataKind.SQLITE, file = text))?.let { found += FoundTarget(it, token.start, token.end) }
    }
  }

  /** The direct arguments of the call at [block]. An argument that is not simple has a null value. */
  private fun argumentsOf(block: Int): List<kotlin.Pair<String?, Token>?> {
    val end = close[block] ?: return emptyList()
    val result = ArrayList<kotlin.Pair<String?, Token>?>()
    var start = block + 1
    for (i in block + 1..end) {
      if (i != end && !(parent[i] == block && tokens[i].isSign(","))) continue
      if (i > start) result += value(start)
      start = i + 1
    }
    return result
  }

  private fun name(block: Int): String = tokens.getOrNull(block - 1)?.takeIf { it.type == TokenType.WORD }?.value?.lowercase().orEmpty()

  /** `getConnection(url, "user", "password")` and `new PDO(url, 'user', 'password')`. */
  private fun arguments(i: Int, target: Target) {
    val block = parent[i]
    if (block < 0 || !tokens[block].isSign("(") || name(block) !in setOf("getconnection", "pdo") || target.user.isNotEmpty()) return
    val values = argumentsOf(block)
    if (values.firstOrNull()?.second !== tokens[i]) return
    target.user = values.getOrNull(1)?.first.orEmpty()
    target.password = values.getOrNull(2)?.first
  }

  /** `new mysqli("localhost", "root", "secret", "shop")` and `new Jedis("localhost", 6379)`. */
  private fun positional(i: Int, block: Int, host: String): Boolean {
    if (tokens[block + 1] !== tokens[i] || !ConnectionText.validHost(host) || tokens.getOrNull(i + 1)?.isSign(",") != true) return false
    val values = argumentsOf(block).map { it?.first }
    val name = name(block)
    val kind = headKind(block)
    val target = when {
      name in setOf("mysqli", "mysqli_connect", "mysql_connect") || kind == DataKind.MYSQL && name == "connect" ->
        Target(DataKind.MYSQL, host, values.getOrNull(4)?.toIntOrNull(), values.getOrNull(3).orEmpty(), values.getOrNull(1).orEmpty(), values.getOrNull(2))
      (kind == DataKind.REDIS || kind == DataKind.MONGODB || kind == DataKind.CASSANDRA) && values.getOrNull(1)?.toIntOrNull() != null ->
        Target(kind, host, values[1]?.toInt())
      name in setOf("connect", "pconnect") && fileKind == DataKind.REDIS && values.getOrNull(1)?.toIntOrNull() == 6379 -> Target(DataKind.REDIS, host, 6379)
      else -> return false
    }
    ConnectionText.clean(target)?.let { found += FoundTarget(it, tokens[i].start, tokens[i].end) }
    return true
  }

  private companion object {
    val TYPES = setOf("string", "str", "int", "integer", "number", "char", "uint16", "int32", "u16", "long")
    val DECLARATIONS = setOf("var", "const", "let", "val", "final", "static", "private", "public")
    val KEY_CALLS = setOf("put", "setproperty", "define", "putenv", "set", "setdefault", "addproperty")
    val SETTERS = setOf("url", "jdbcurl", "host", "hostname", "server", "servername", "port", "portnumber", "username", "user", "password", "database", "databasename", "dbname")
    val ENVIRONMENT = setOf("env", "getenv", "environ", "environment", "environmentvariable", "getenvironmentvariable", "lookupenv", "getenvordefault")
    val WRAPPERS = setOf("to_string", "tostring", "into", "from", "to_owned", "string", "str", "int", "integer", "aws", "ptr", "pointer", "nameof")
    val ENV_NAME = Regex("[A-Z][A-Z0-9]*(_[A-Z0-9]+)*")
    val SQLITE_FILE = Regex("""\.(db|db3|sqlite|sqlite3)$""", RegexOption.IGNORE_CASE)
  }
}

/** Puts the known values into `${NAME}`, `${NAME:default}`, `{name}`, `#{name}`, `%env(NAME)%`, `%s` and `<name>`. */
internal object Placeholders {
  private val DOLLAR = Regex("""\$\{([^{}]*)}""")
  private val NAME = Regex("""^([A-Za-z_][A-Za-z0-9_.-]*?)(?:(?::-|:|-)(.*))?$""")
  private val PLAIN = Regex("""\$([A-Za-z_][A-Za-z0-9_]*)""")
  private val SYMFONY = Regex("""%env\((?:\w+:)*(\w+)\)%""")
  private val BRACES = Regex("""#?\{\{?\s*([A-Za-z_][\w.]*)?(?:[:!\[(][^{}]*)?\s*}?}""")
  private val PRINTF = Regex("""%(?:[sv]|d(?![0-9a-fA-F]))""")
  private val ANGLE = Regex("""<[\w .-]+>""")

  /** An unknown name becomes [ConnectionText.UNKNOWN]. [braces] also reads the forms that only code has. */
  fun resolve(text: String, braces: Boolean = false, value: (String) -> String?): String {
    if (text.none { it in "$%{<" }) return text
    val unknown = ConnectionText.UNKNOWN.toString()
    fun plain(match: MatchResult) = value(match.groupValues[1])
    var result = text
    // A default can hold another placeholder: ${A:${B:x}}.
    repeat(4) {
      result = DOLLAR.replace(result) { match ->
        val parts = NAME.find(match.groupValues[1])
        val name = parts?.groupValues?.get(1).orEmpty()
        val default = parts?.groups?.get(2)?.value?.takeIf { !it.startsWith("?") }
        (value(name) ?: value(name.substringAfterLast('.')) ?: default ?: unknown)
      }
    }
    result = SYMFONY.replace(result) { plain(it) ?: unknown }
    result = PLAIN.replace(result) { plain(it) ?: it.value }
    if (braces) {
      result = BRACES.replace(result) { match -> match.groupValues[1].takeIf { it.isNotEmpty() }?.let { value(it) ?: value(it.substringAfterLast('.')) } ?: unknown }
      result = PRINTF.replace(result, unknown)
    }
    return ANGLE.replace(result, unknown)
  }
}
