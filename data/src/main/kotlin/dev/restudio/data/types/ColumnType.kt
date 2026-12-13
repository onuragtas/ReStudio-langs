package dev.restudio.data.types

import java.math.BigInteger

/** What the values of a column are, for the cell editor and the check before the write. */
enum class ColumnKind {
  TEXT, INTEGER, DECIMAL, FLOAT, BOOLEAN, DATE, TIME, TIMESTAMP, JSON,

  /** A type that only the database can check, for example an interval, an array or an enum. */
  OTHER;

  val isNumber: Boolean get() = this == INTEGER || this == DECIMAL || this == FLOAT
  val isTemporal: Boolean get() = this == DATE || this == TIME || this == TIMESTAMP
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
)
