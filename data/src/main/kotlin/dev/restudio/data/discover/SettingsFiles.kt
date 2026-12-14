package dev.restudio.data.discover

/** One `name = value` of a settings file. [name] has the full path, for example `spring.datasource.url`. */
internal class RawSetting(val name: String, val value: String, val start: Int, val end: Int, val indent: Int = 0)

/** Reads the settings files without a full parser, because the scan also needs the offset of each value. */
internal object SettingsFiles {
  private val ENV_LINE = Regex("""^[ \t]*(?:export[ \t]+|ENV[ \t]+|ARG[ \t]+)?([A-Za-z_][A-Za-z0-9_.]*)[ \t]*=[ \t]*(.*)$""", RegexOption.MULTILINE)
  private val PROPERTY = Regex("""^[ \t]*([A-Za-z0-9_.\[\]-]+)[ \t]*[=:][ \t]*(.*)$""", RegexOption.MULTILINE)
  private val SECTION = Regex("""^[ \t]*\[+([^\]]+)]+""")

  /** `.env` files, shell scripts and Dockerfiles. */
  fun environment(text: String): List<RawSetting> = ENV_LINE.findAll(text).map { setting("", it.groupValues[1], it.groups[2]!!, spaceComment = true) }.toList()

  fun properties(text: String): List<RawSetting> =
    PROPERTY.findAll(text).map { setting("", it.groupValues[1], it.groups[2]!!, spaceComment = false) }.toList()

  /** `.ini`, `.cfg` and `.toml`. The section goes before the name. */
  fun sections(text: String): List<RawSetting> {
    val result = ArrayList<RawSetting>()
    var section = ""
    lines(text) { line, offset ->
      val head = SECTION.find(line)
      if (head != null) section = head.groupValues[1].trim() + "."
      else PROPERTY.find(line)?.let { match ->
        val group = match.groups[2]!!
        result += setting(section, match.groupValues[1], group, spaceComment = true, offset = offset)
      }
    }
    return result
  }

  private val XML = Regex("""name\s*=\s*"([^"]+)"\s+value\s*=\s*"([^"]*)"|<([A-Za-z][\w.-]*)>([^<>]+)</|([A-Za-z][\w.-]*)\s*=\s*"([^"]*)"""")

  fun xml(text: String): List<RawSetting> = XML.findAll(text).map { match ->
    val name = listOf(1, 3, 5).firstNotNullOf { match.groups[it]?.value }
    val value = listOf(2, 4, 6).firstNotNullOf { match.groups[it] }
    val plain = value.value.trim().replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
    RawSetting(name, plain, value.range.first, value.range.last + 1)
  }.toList()

  private val YAML_KEY = Regex("""^("[^"]*"|'[^']*'|[^\s:#'"{\[][^:#]*?)\s*:(?:\s+(.*))?$""")

  /**
   * The values of a YAML file with their paths. A list item has its number in the path. The reader does not know anchors
   * and multi-line texts. Their lines give no values or useless ones.
   */
  fun yaml(text: String): List<RawSetting> {
    val result = ArrayList<RawSetting>()
    // The open parents: the indent of the key and its name.
    val path = ArrayList<Pair<Int, String>>()
    val items = HashMap<String, Int>()
    var document = 0
    fun prefix() = path.joinToString(".") { it.second }
    lines(text) { line, offset ->
      if (line.startsWith("---")) { document++; path.clear(); if (document > 1) path += -2 to "doc$document"; return@lines }
      var indent = line.indexOfFirst { it != ' ' && it != '\t' }
      if (indent < 0 || line[indent] == '#') return@lines
      // A list can have the same indent as its key.
      val item = line.startsWith("- ", indent) || line.trim() == "-"
      while (path.isNotEmpty() && (path.last().first > indent || path.last().first == indent && !(item && !path.last().second.startsWith("#")))) path.removeLast()
      while (line.startsWith("- ", indent)) {
        val parent = prefix()
        val number = items.merge(parent, 1, Int::plus)
        path += indent to "#$number"
        indent += 2
        while (indent < line.length && line[indent] == ' ') indent++
      }
      if (indent >= line.length) return@lines
      val rest = line.substring(indent)
      val match = YAML_KEY.find(rest)
      if (match == null) {
        val (value, start) = plain(rest, offset + indent, spaceComment = true)
        if (value.isNotEmpty()) result += RawSetting(prefix(), value, start, start + value.length, indent)
        return@lines
      }
      val key = match.groupValues[1].trim('"', '\'')
      path += indent to key
      val group = match.groups[2] ?: return@lines
      val (value, start) = plain(group.value, offset + indent + group.range.first, spaceComment = true)
      if (value.isNotEmpty() && value !in setOf("|", ">", "|-", ">-")) result += RawSetting(prefix(), value, start, start + value.length, indent)
    }
    return result
  }

  private inline fun lines(text: String, block: (String, Int) -> Unit) {
    var start = 0
    while (start <= text.length) {
      val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
      block(text.substring(start, end).trimEnd('\r'), start)
      start = end + 1
    }
  }

  private fun setting(section: String, name: String, group: MatchGroup, spaceComment: Boolean, offset: Int = 0): RawSetting {
    val (value, start) = plain(group.value, offset + group.range.first, spaceComment)
    return RawSetting(section + name, value, start, start + value.length)
  }

  /** Removes the quotes and the comment after the value. Gives the value and its offset. */
  private fun plain(raw: String, offset: Int, spaceComment: Boolean): Pair<String, Int> {
    val quote = raw.firstOrNull()
    if (quote == '"' || quote == '\'') {
      val close = raw.indexOf(quote, 1)
      if (close > 0) return raw.substring(1, close) to offset + 1
    }
    val comment = if (spaceComment) Regex("""(^|\s)#""").find(raw)?.range?.first ?: raw.length else raw.length
    return raw.substring(0, comment).trim() to offset
  }
}
