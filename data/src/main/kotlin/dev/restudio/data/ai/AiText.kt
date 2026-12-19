package dev.restudio.data.ai

/** Turns the Markdown answers of the AI into console text and plain text. */
object AiText {
  private val FENCE = Regex("""```[\w+-]*[ \t]*\r?\n(.*?)```""", RegexOption.DOT_MATCHES_ALL)

  /** The text of the first fenced code block of [answer], or the whole answer when it has no block. */
  fun code(answer: String): String = (FENCE.find(answer)?.groupValues?.get(1) ?: answer).trim()

  private val THINKING = Regex("""<think>.*?(?:</think>|$)""", RegexOption.DOT_MATCHES_ALL)
  private val OPEN_FENCE = Regex("""^```[\w+-]*[ \t]*\r?\n?""")

  /**
   * The commit message in [answer], also in a part of an answer that still arrives. The thinking of a local model
   * and the marks of a code block go away.
   */
  fun commitMessage(answer: String): String {
    val text = answer.replace(THINKING, "").trim()
    FENCE.find(text)?.let { return it.groupValues[1].trim() }
    return text.replace(OPEN_FENCE, "").removeSuffix("```").trim()
  }

  /** The first line of a console comment that asks the AI, for example `-- ai: the ten largest orders`. */
  private val AI_COMMENT = Regex("""^\s*(?:--|//|#)\s*ai\s*:\s*(.*)$""", RegexOption.IGNORE_CASE)

  /** The question of an AI comment [line], or null when the line is not an AI comment. */
  fun question(line: String): String? = AI_COMMENT.find(line)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

  /**
   * [markdown] as plain text. The code blocks keep their lines with an indent. The headings, the emphasis and the
   * inline code lose their marks.
   */
  fun plain(markdown: String): String {
    val out = StringBuilder()
    var inCode = false
    for (line in markdown.lines()) {
      if (line.trimStart().startsWith("```")) {
        inCode = !inCode
        continue
      }
      if (inCode) {
        out.append("    ").append(line).append('\n')
        continue
      }
      var text = line.replace(Regex("""^\s{0,3}#{1,6}\s+"""), "")
      text = text.replace(Regex("""^(\s*)[*+-]\s+"""), "$1- ")
      text = text.replace(Regex("""\*\*(.+?)\*\*|__(.+?)__""")) { it.groupValues[1].ifEmpty { it.groupValues[2] } }
      text = text.replace(Regex("""(?<![\w*])\*(?!\s)(.+?)(?<!\s)\*(?![\w*])""")) { it.groupValues[1] }
      text = text.replace(Regex("""`([^`]+)`"""), "$1")
      text = text.replace(Regex("""\[([^\]]+)]\(([^)]+)\)"""), "$1 ($2)")
      out.append(text).append('\n')
    }
    return out.toString().trimEnd()
  }
}
