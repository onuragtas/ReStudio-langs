package dev.restudio.data.grid

import java.math.BigDecimal
import java.net.URLDecoder
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.Instant
import java.util.Base64
import java.util.Locale

/**
 * The display forms of a column. A form changes only the text that the grid shows; the value stays the same. A value
 * that the form cannot read shows as it is.
 */
enum class ValueTransform(val key: String) {
  TEXT("grid.show.text"),
  HEX("grid.show.hex"),
  BASE64_DECODED("grid.show.base64"),
  URL_DECODED("grid.show.url"),
  NUMBER("grid.show.number"),
  UNIX_SECONDS("grid.show.unix.seconds"),
  UNIX_MILLIS("grid.show.unix.millis");

  fun apply(text: String): String = runCatching {
    when (this) {
      TEXT -> text
      HEX -> text.toByteArray(Charsets.UTF_8).joinToString(" ") { "%02X".format(it) }
      BASE64_DECODED -> String(Base64.getDecoder().decode(text.trim()), Charsets.UTF_8)
      URL_DECODED -> URLDecoder.decode(text, Charsets.UTF_8)
      NUMBER -> GROUPED.get().format(BigDecimal(text.trim()))
      UNIX_SECONDS -> Instant.ofEpochSecond(text.trim().toLong()).toString()
      UNIX_MILLIS -> Instant.ofEpochMilli(text.trim().toLong()).toString()
    }
  }.getOrDefault(text)

  private companion object {
    /** A number with a group separator every three digits, as `1,234,567.5`. The format is not thread-safe. */
    val GROUPED: ThreadLocal<DecimalFormat> = ThreadLocal.withInitial {
      DecimalFormat("#,##0.##########", DecimalFormatSymbols.getInstance(Locale.ROOT))
    }
  }
}
