package dev.restudio.data.types

import java.math.BigInteger

/** What the values of a column are, for the cell editor and the check before the write. */
enum class ColumnKind {
  TEXT, INTEGER, DECIMAL, FLOAT, BOOLEAN, DATE, TIME, TIMESTAMP, JSON,

  /** An array in the form of [ArrayText]. */
  ARRAY,

  /** A type that only the database can check, for example an interval or an enum. */
  OTHER;

  val isNumber: Boolean get() = this == INTEGER || this == DECIMAL || this == FLOAT
  val isTemporal: Boolean get() = this == DATE || this == TIME || this == TIMESTAMP
}

/** A check that only one database needs, for example for the BSON types. */
fun interface ValueRule {
  /** The message for a [text] that is not good, or null. */
  fun error(text: String): String?
}

/**
 * The type of a table column. A null limit means that the database has no limit, or that the driver does not know it.
 *
 * The text of a value is the text that the driver gives for the column, for example `t` for a true of PostgreSQL.
 */
data class ColumnType(
  val kind: ColumnKind,
  /** The name of the type in the database, in lower case, for the messages. */
  val name: String,
  /** The range of an [ColumnKind.INTEGER]. */
  val min: BigInteger? = null,
  val max: BigInteger? = null,
  /** The number of digits before the decimal point. */
  val integerDigits: Int? = null,
  /** The number of digits after the decimal point. */
  val scale: Int? = null,
  /** True when a time or a timestamp can have a time zone. */
  val zone: Boolean = false,
  /** Special values in lower case that the database accepts, for example `infinity`. */
  val words: Set<String> = emptySet(),
  /** True when the database keeps any value in the column, as SQLite does. The check then accepts each number. */
  val loose: Boolean = false,
  val trueText: String = "1",
  val falseText: String = "0",
  /** The length of a [ColumnKind.TEXT]. */
  val length: TextLength? = null,
  /** The type of the elements of an [ColumnKind.ARRAY]. Null when only the database can check them. */
  val element: ColumnType? = null,
  /** Replaces the check of the [kind]. */
  val rule: ValueRule? = null,
  /** True when the database does not accept a null. */
  val required: Boolean = false,
  /** True when a new row must give a value, because the column is [required] and the database cannot fill it. */
  val needsValue: Boolean = false,
  /** True when an empty text is a null, as in Oracle. */
  val emptyIsNull: Boolean = false,
)

/** The greatest length of a text. */
data class TextLength(
  val max: Int,
  val unit: Unit = Unit.CHARACTERS,
  /** The limit in UTF-8 bytes, when the column has one too. */
  val maxBytes: Int? = null,
  /** True when the database removes the spaces at the end that are too many. */
  val cutsSpaces: Boolean = true,
) {
  enum class Unit { CHARACTERS, UTF16 }
}
