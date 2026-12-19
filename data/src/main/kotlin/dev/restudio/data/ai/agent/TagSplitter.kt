package dev.restudio.data.ai.agent

/**
 * Splits a text stream at the [open] and [close] tags. [onOutside] gets the text outside the tags, [onInside] the text
 * between them. A tag can arrive in two parts, so the end of the text waits for the next part. The tags are not
 * given to the callbacks.
 */
class TagSplitter(
  private val open: String,
  private val close: String,
  private val onOutside: (String) -> Unit,
  private val onInside: (String) -> Unit,
  /** True: the rest of the line after [open] is dropped, for example the language of a Markdown code block. */
  private val dropOpenLine: Boolean = false,
  /** Called after each [close] tag, and at [finish] when the text ends inside the tags. */
  private val onClose: () -> Unit = {},
) {
  private var inside = false
  private var dropping = false
  private val pending = StringBuilder()

  val isInside: Boolean get() = inside

  fun accept(part: String) {
    pending.append(part)
    drain(end = false)
  }

  fun finish() {
    drain(end = true)
    if (inside) {
      inside = false
      onClose()
    }
  }

  private fun drain(end: Boolean) {
    while (true) {
      if (dropping) {
        val newline = pending.indexOf("\n")
        if (newline in 0..MAX_OPEN_LINE) {
          pending.delete(0, newline + 1)
          dropping = false
        }
        else if (newline > MAX_OPEN_LINE || pending.length > MAX_OPEN_LINE || end) {
          // No short line after the tag: it is not a language name, so keep the text.
          dropping = false
        }
        else return
      }
      val tag = if (inside) close else open
      val index = pending.indexOf(tag)
      if (index >= 0) {
        emit(pending.substring(0, index))
        pending.delete(0, index + tag.length)
        inside = !inside
        dropping = inside && dropOpenLine
        if (!inside) onClose()
        continue
      }
      val keep = if (end) 0 else (tag.length - 1 downTo 1).firstOrNull { pending.endsWith(tag.substring(0, it)) } ?: 0
      emit(pending.substring(0, pending.length - keep))
      pending.delete(0, pending.length - keep)
      return
    }
  }

  private companion object {
    /** The longest text after [open] that counts as the rest of the tag line. */
    const val MAX_OPEN_LINE = 32
  }

  private fun emit(text: String) {
    if (text.isEmpty()) return
    if (inside) onInside(text) else onOutside(text)
  }
}
