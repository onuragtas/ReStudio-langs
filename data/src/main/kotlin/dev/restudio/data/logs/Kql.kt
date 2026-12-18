package dev.restudio.data.logs

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * Translates the Kibana Query Language (KQL) to the Elasticsearch query DSL, as Kibana does it in the browser.
 *
 * The grammar: `or`, `and` and `not` (any case) with parentheses; `field: value`; `field: (a or b)`; `field: "a phrase"`;
 * `field: val*` (wildcard); `field: *` (the field exists); `field > 10` with `<`, `<=`, `>`, `>=`; `field: { query }`
 * for a nested field; a value without a field searches all fields. A backslash escapes `\():<>"*{}` and spaces.
 */
object Kql {
  class KqlException(message: String, val position: Int) : IllegalArgumentException(message)

  /** The query of [text]. An empty text gives `match_all`. */
  fun toDsl(text: String): JsonObject {
    if (text.isBlank()) return obj("match_all", JsonObject())
    val parser = Parser(tokenize(text))
    val node = parser.orExpression(null)
    if (!parser.atEnd()) throw KqlException("Unexpected '${parser.peek()?.text}'", parser.peek()?.position ?: text.length)
    return node
  }

  /** The field names of [text], for the completion and the tests. */
  fun fields(text: String): List<String> {
    val tokens = runCatching { tokenize(text) }.getOrElse { return emptyList() }
    return tokens.indices.filter { tokens[it].type == Type.WORD && tokens.getOrNull(it + 1)?.type in setOf(Type.COLON, Type.RANGE) }.map { tokens[it].text }
  }

  private enum class Type { WORD, QUOTED, COLON, RANGE, LPAREN, RPAREN, LBRACE, RBRACE }

  /** One token. A [Type.WORD] keeps [wildcard] when it has an unescaped `*`; its [text] has no escapes. */
  private data class Token(val type: Type, val text: String, val position: Int, val wildcard: Boolean = false, val raw: String = text)

  private fun tokenize(text: String): List<Token> {
    val tokens = ArrayList<Token>()
    var i = 0
    while (i < text.length) {
      val c = text[i]
      when {
        c.isWhitespace() -> i++
        c == ':' -> tokens += Token(Type.COLON, ":", i++)
        c == '(' -> tokens += Token(Type.LPAREN, "(", i++)
        c == ')' -> tokens += Token(Type.RPAREN, ")", i++)
        c == '{' -> tokens += Token(Type.LBRACE, "{", i++)
        c == '}' -> tokens += Token(Type.RBRACE, "}", i++)
        c == '<' || c == '>' -> {
          val op = if (i + 1 < text.length && text[i + 1] == '=') text.substring(i, i + 2) else c.toString()
          tokens += Token(Type.RANGE, op, i)
          i += op.length
        }
        c == '"' -> {
          val start = i++
          val value = StringBuilder()
          while (i < text.length && text[i] != '"') {
            if (text[i] == '\\' && i + 1 < text.length) i++
            value.append(text[i++])
          }
          if (i >= text.length) throw KqlException("The quote is not closed", start)
          i++
          tokens += Token(Type.QUOTED, value.toString(), start)
        }
        else -> {
          val start = i
          val value = StringBuilder()
          val raw = StringBuilder()
          var wildcard = false
          while (i < text.length && !text[i].isWhitespace() && text[i] !in "():<>\"{}") {
            if (text[i] == '\\' && i + 1 < text.length) {
              raw.append(text[i]).append(text[i + 1])
              value.append(text[i + 1])
              i += 2
              continue
            }
            if (text[i] == '*') wildcard = true
            raw.append(text[i])
            value.append(text[i++])
          }
          tokens += Token(Type.WORD, value.toString(), start, wildcard, raw.toString())
        }
      }
    }
    return tokens
  }

  private class Parser(val tokens: List<Token>) {
    var position = 0

    fun atEnd() = position >= tokens.size
    fun peek(): Token? = tokens.getOrNull(position)
    private fun next(): Token = tokens.getOrNull(position++) ?: throw KqlException("The query ends too early", tokens.lastOrNull()?.let { it.position + it.text.length } ?: 0)
    private fun keyword(word: String): Boolean = peek()?.let { it.type == Type.WORD && !it.wildcard && it.raw.equals(word, ignoreCase = true) } == true

    /** [field] is set inside `field: ( ... )`; then the words are values of that field. */
    fun orExpression(field: String?): JsonObject {
      val parts = arrayListOf(andExpression(field))
      while (keyword("or")) {
        position++
        parts += andExpression(field)
      }
      return if (parts.size == 1) parts[0] else bool("should", parts).also { it.getAsJsonObject("bool").addProperty("minimum_should_match", 1) }
    }

    private fun andExpression(field: String?): JsonObject {
      val parts = arrayListOf(notExpression(field))
      while (keyword("and")) {
        position++
        parts += notExpression(field)
      }
      return if (parts.size == 1) parts[0] else bool("filter", parts)
    }

    private fun notExpression(field: String?): JsonObject {
      if (keyword("not")) {
        position++
        return bool("must_not", listOf(notExpression(field)))
      }
      return primary(field)
    }

    private fun primary(field: String?): JsonObject {
      val token = peek() ?: throw KqlException("The query ends too early", tokens.lastOrNull()?.let { it.position + 1 } ?: 0)
      if (token.type == Type.LPAREN) {
        position++
        val inner = orExpression(field)
        expect(Type.RPAREN)
        return inner
      }
      if (field != null) return value(field, next())
      if (token.type == Type.WORD) {
        val after = tokens.getOrNull(position + 1)
        if (after?.type == Type.COLON) {
          position += 2
          val name = token.text
          return when (peek()?.type) {
            Type.LPAREN -> {
              position++
              orExpression(name).also { expect(Type.RPAREN) }
            }
            Type.LBRACE -> {
              position++
              val inner = orExpression(null)
              expect(Type.RBRACE)
              obj("nested", JsonObject().apply {
                addProperty("path", name)
                add("query", prefixFields(inner, name))
                addProperty("score_mode", "none")
              })
            }
            else -> value(name, next())
          }
        }
        if (after?.type == Type.RANGE) {
          position += 2
          val op = after.text
          val bound = next()
          if (bound.type != Type.WORD && bound.type != Type.QUOTED) throw KqlException("A value must follow '$op'", bound.position)
          val key = when (op) { "<" -> "lt"; "<=" -> "lte"; ">" -> "gt"; else -> "gte" }
          return obj("range", JsonObject().apply { add(token.text, JsonObject().apply { addProperty(key, bound.text) }) })
        }
      }
      return value(null, next())
    }

    private fun value(field: String?, token: Token): JsonObject = when (token.type) {
      Type.QUOTED -> if (field == null) multiMatch(token.text, "phrase", null) else if (field.contains('*')) multiMatch(token.text, "phrase", field)
                     else obj("match_phrase", JsonObject().apply { addProperty(field, token.text) })
      Type.WORD -> when {
        field != null && token.text == "*" && !token.raw.startsWith("\\") -> obj("exists", JsonObject().apply { addProperty("field", field) })
        token.wildcard -> obj("query_string", JsonObject().apply {
          if (field != null) add("fields", JsonArray().apply { add(field) })
          addProperty("query", wildcardQuery(token.raw))
          addProperty("analyze_wildcard", true)
        })
        field == null -> multiMatch(token.text, "best_fields", null)
        field.contains('*') -> multiMatch(token.text, "best_fields", field)
        else -> obj("match", JsonObject().apply { addProperty(field, token.text) })
      }
      else -> throw KqlException("Unexpected '${token.text}'", token.position)
    }

    private fun expect(type: Type) {
      val token = peek() ?: throw KqlException("'${if (type == Type.RPAREN) ")" else "}"}' is missing", tokens.lastOrNull()?.let { it.position + it.text.length } ?: 0)
      if (token.type != type) throw KqlException("Unexpected '${token.text}'", token.position)
      position++
    }
  }

  /** The `query_string` text of a KQL wildcard word: the Lucene special characters other than `*` are escaped. */
  private fun wildcardQuery(raw: String): String {
    val out = StringBuilder()
    var i = 0
    while (i < raw.length) {
      val c = raw[i]
      if (c == '\\' && i + 1 < raw.length) {
        out.append('\\').append(raw[i + 1])
        i += 2
        continue
      }
      if (c != '*' && c in "+-=&|!(){}[]^\"~?:\\/ ") out.append('\\')
      out.append(c)
      i++
    }
    return out.toString()
  }

  private fun multiMatch(text: String, type: String, field: String?) = obj("multi_match", JsonObject().apply {
    addProperty("type", type)
    addProperty("query", text)
    addProperty("lenient", true)
    if (field != null) add("fields", JsonArray().apply { add(field) })
  })

  private fun bool(kind: String, parts: List<JsonObject>) = obj("bool", JsonObject().apply { add(kind, JsonArray().apply { parts.forEach(::add) }) })

  private fun obj(key: String, value: com.google.gson.JsonElement) = JsonObject().apply { add(key, value) }

  /** Puts `path.` before the field names of the nested query, as Kibana does. */
  private fun prefixFields(query: JsonObject, path: String): JsonObject {
    val copy = query.deepCopy()
    fun walk(node: com.google.gson.JsonElement, parentKey: String?) {
      when {
        node is JsonObject -> {
          val entries = node.entrySet().toList()
          for ((key, value) in entries) {
            if (parentKey in setOf("match", "match_phrase", "range") && !key.startsWith("$path.")) {
              node.remove(key)
              node.add("$path.$key", value)
            }
            else if (parentKey == "exists" && key == "field") node.addProperty("field", "$path.${value.asString}")
            else if (key == "fields" && value.isJsonArray) {
              val fields = JsonArray().apply { value.asJsonArray.forEach { add("$path.${it.asString}") } }
              node.add("fields", fields)
            }
            else walk(value, key)
          }
        }
        node.isJsonArray -> node.asJsonArray.forEach { walk(it, parentKey) }
      }
    }
    walk(copy, null)
    return copy
  }
}
