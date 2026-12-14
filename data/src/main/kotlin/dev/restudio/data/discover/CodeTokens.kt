package dev.restudio.data.discover

internal enum class TokenType { WORD, TEXT, NUMBER, SIGN }

/** [start] and [end] are the offsets in the file. For a [TokenType.TEXT] they are the offsets inside the quotes. */
internal class Token(val type: TokenType, val value: String, val start: Int, val end: Int, val line: Int) {
  fun isSign(text: String): Boolean = type == TokenType.SIGN && value == text
}

/**
 * Splits source code into tokens. One small reader serves all languages, because the scan needs only the literals, the
 * names, the brackets and no comments.
 */
internal object CodeTokens {
  private val HASH_COMMENTS = setOf("py", "rb", "php", "sh", "bash", "zsh", "yml", "yaml", "toml", "ex", "exs", "pl", "r", "tf", "tfvars", "hcl", "conf", "jl")
  private val DASH_COMMENTS = setOf("lua", "sql", "hs", "elm")
  private val SIGNS = listOf("=>", ":=", "||", "??", "?:", "->", "::", "==", "!=", "<=", ">=", "&&", "+=")

  fun read(text: CharSequence, extension: String): List<Token> {
    val tokens = ArrayList<Token>()
    val hash = extension in HASH_COMMENTS
    val dash = extension in DASH_COMMENTS
    var i = 0
    var line = 0
    fun at(s: String, offset: Int = i) = text.startsWith(s, offset)
    fun skipTo(end: Int) {
      while (i < end) { if (text[i] == '\n') line++; i++ }
    }
    while (i < text.length) {
      val c = text[i]
      when {
        c.isWhitespace() -> skipTo(i + 1)
        at("//") && !dash || hash && c == '#' || dash && at("--") -> skipTo(text.indexOf('\n', i).let { if (it < 0) text.length else it })
        at("/*") -> skipTo(text.indexOf("*/", i + 2).let { if (it < 0) text.length else it + 2 })
        at("\"\"\"") || at("'''") -> {
          val quote = text.substring(i, i + 3)
          val close = text.indexOf(quote, i + 3).let { if (it < 0) text.length else it }
          tokens += Token(TokenType.TEXT, text.substring(i + 3, close), i + 3, close, line)
          skipTo(minOf(close + 3, text.length))
        }
        c == '"' || c == '\'' || c == '`' -> {
          val value = StringBuilder()
          var j = i + 1
          while (j < text.length && text[j] != c && (text[j] != '\n' || c == '`')) {
            if (text[j] == '\\' && c != '`' && j + 1 < text.length) {
              j++
              // A Windows path keeps its backslash: "C:\data".
              if (text[j] !in "\\\"'$/") value.append('\\')
            }
            value.append(text[j])
            j++
          }
          if (j < text.length && text[j] == c) {
            tokens += Token(TokenType.TEXT, value.toString(), i + 1, j, line)
            skipTo(j + 1)
          }
          // No closing quote on the line: a Rust lifetime or an apostrophe.
          else skipTo(i + 1)
        }
        c.isDigit() -> {
          var j = i
          while (j < text.length && (text[j].isLetterOrDigit() || text[j] == '_' || text[j] == '.')) j++
          tokens += Token(TokenType.NUMBER, text.substring(i, j).replace("_", ""), i, j, line)
          i = j
        }
        c.isLetter() || c == '_' || c == '$' && i + 1 < text.length && (text[i + 1].isLetter() || text[i + 1] == '_') -> {
          var j = i + 1
          while (j < text.length && (text[j].isLetterOrDigit() || text[j] == '_')) j++
          tokens += Token(TokenType.WORD, text.substring(i, j).removePrefix("$"), i, j, line)
          i = j
        }
        else -> {
          val sign = SIGNS.firstOrNull { at(it) } ?: c.toString()
          tokens += Token(TokenType.SIGN, sign, i, i + sign.length, line)
          i += sign.length
        }
      }
    }
    return tokens
  }
}
