package dev.restudio.core.dap

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** Reads the value of a string and of a byte array as the debug adapters print it. */
internal object ValueText {
  /** A string that the adapter printed in quotes. [omitted] is the number of bytes that Delve left out at the end. */
  class Quoted(val bytes: ByteArray, val omitted: Int) {
    val text: String get() = String(bytes, Charsets.UTF_8)
  }

  private val BYTES = Regex("""(byte\[]|\[\d*](uint8|byte)|\S*json\.RawMessage|Buffer|Uint8Array|_?Uint8(List|ArrayView)|System\.Collections\.Generic\.List<byte>)""")
  private val INDEX = Regex("""\[?(\d+)]?""")
  private val NUMBER = Regex("""^(\d{1,3})\b""")
  private val MORE = Regex("""\.\.\.\+(\d+) more$""")
  private const val BYTES_IN_LINE = 16

  fun isBytes(type: String?): Boolean = type != null && BYTES.matches(type.trim())

  /** The value of an empty array or of a null array. There is nothing to show. */
  fun isEmptyBytes(value: String): Boolean = value == "null" || value == "{byte[0]}" || value.contains("(0) []") || value.contains("len: 0,") || value.contains("= nil") || value == "nil"

  /** One element of a byte array, for example `[3]` with `121 = 0x79`. An other child, for example `length`, gives null. */
  fun element(name: String, value: String): Pair<Int, Byte>? {
    val index = INDEX.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull() ?: return null
    val number = NUMBER.find(value)?.groupValues?.get(1)?.toInt()?.takeIf { it <= 0xFF } ?: return null
    return index to number.toByte()
  }

  /** Takes the quotes off. With [escaped] it also reads the escapes. PHP prints the characters as they are. */
  fun unquote(value: String, escaped: Boolean): Quoted? {
    val quote = value.firstOrNull()?.takeIf { it in "\"'`" } ?: return null
    if (value.length < 2 || value.last() != quote) return null
    var text = value.substring(1, value.length - 1)
    val more = MORE.find(text)
    if (more != null) text = text.substring(0, more.range.first)
    val bytes = if (escaped) unescape(text) else text.toByteArray()
    return Quoted(bytes, more?.groupValues?.get(1)?.toIntOrNull() ?: 0)
  }

  /** `\x80` in a Go string is one byte and not a character, so the result is bytes. */
  private fun unescape(text: String): ByteArray {
    val out = ByteArrayOutputStream(text.length)
    val plain = StringBuilder()
    fun flush() {
      out.writeBytes(plain.toString().toByteArray())
      plain.clear()
    }
    var i = 0
    while (i < text.length) {
      val char = text[i++]
      if (char != '\\' || i == text.length) {
        plain.append(char)
        continue
      }
      fun hex(length: Int): Int? = text.substring(i, minOf(i + length, text.length)).takeIf { it.length == length }?.toIntOrNull(16)?.also { i += length }
      when (val escape = text[i++]) {
        'n' -> plain.append('\n')
        't' -> plain.append('\t')
        'r' -> plain.append('\r')
        '0' -> plain.append('\u0000')
        'a' -> plain.append('\u0007')
        'b' -> plain.append('\b')
        'f' -> plain.append('\u000C')
        'v' -> plain.append('\u000B')
        'x' -> hex(2)?.let { flush(); out.write(it) } ?: plain.append("\\x")
        'u' -> hex(4)?.let { plain.append(it.toChar()) } ?: plain.append("\\u")
        'U' -> hex(8)?.takeIf(Character::isValidCodePoint)?.let { plain.appendCodePoint(it) } ?: plain.append("\\U")
        '\\', '"', '\'', '`', '$' -> plain.append(escape)
        else -> plain.append('\\').append(escape)
      }
    }
    flush()
    return out.toByteArray()
  }

  /** Shows UTF-8 text as text, and other bytes as a table of hexadecimal numbers. */
  fun show(bytes: ByteArray): String = text(bytes) ?: hex(bytes)

  private fun text(bytes: ByteArray): String? {
    val text = try {
      Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    }
    catch (_: CharacterCodingException) {
      return null
    }
    return text.takeIf { it.none { char -> char.isISOControl() && char !in "\n\r\t" } }
  }

  private fun hex(bytes: ByteArray): String = bytes.asList().chunked(BYTES_IN_LINE).withIndex().joinToString("\n") { (line, part) ->
    val numbers = part.joinToString(" ") { "%02x".format(it) }.padEnd(BYTES_IN_LINE * 3 - 1)
    val characters = part.joinToString("") { (it.toInt().toChar().takeIf { char -> char in ' '..'~' } ?: '.').toString() }
    "%08x  %s  %s".format(line * BYTES_IN_LINE, numbers, characters)
  }
}
