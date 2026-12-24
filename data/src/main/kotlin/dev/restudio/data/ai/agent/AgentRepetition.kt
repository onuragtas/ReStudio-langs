package dev.restudio.data.ai.agent

/**
 * Finds a repetition loop in a streamed model answer. A small or quantized model, in a hard task, can fall into a loop
 * and write the same lines again and again until the token limit. This detector counts the lines of the stream. When
 * one line (long enough to matter) comes back too many times, and the answer is already long, it reports a loop so the
 * agent can stop the call. It reads the text of both the answer and the reasoning.
 */
internal class RepetitionDetector(
  /** The answer must be at least this long before a loop is reported, so a short answer with a refrain is safe. */
  private val minChars: Int = 3000,
  /** The same line this many times is a loop. */
  private val lineLimit: Int = 10,
  /** A line shorter than this is ignored, so blank lines and short words do not count. */
  private val minLineLength: Int = 24,
  /** The counts stop growing after this many distinct lines, to bound the memory. A real loop trips well before it. */
  private val maxDistinct: Int = 20000,
) {
  private val counts = HashMap<String, Int>()
  private val pending = StringBuilder()
  private var total = 0
  private var looping = false

  /** Adds a piece of the stream. Gives true once a loop is found; then it stays true. */
  fun accept(text: String): Boolean {
    if (looping) return true
    total += text.length
    pending.append(text)
    var newline = pending.indexOf("\n")
    while (newline >= 0) {
      consider(pending.substring(0, newline))
      pending.delete(0, newline + 1)
      if (looping) return true
      newline = pending.indexOf("\n")
    }
    return looping
  }

  private fun consider(rawLine: String) {
    val line = rawLine.trim()
    if (line.length < minLineLength || counts.size > maxDistinct) return
    val seen = (counts[line] ?: 0) + 1
    counts[line] = seen
    if (seen >= lineLimit && total >= minChars) looping = true
  }
}
