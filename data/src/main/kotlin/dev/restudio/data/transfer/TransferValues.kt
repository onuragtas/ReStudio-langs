package dev.restudio.data.transfer

import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.SpatialValues
import java.math.BigDecimal
import java.sql.Blob
import java.sql.Clob
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types

/**
 * Reads a value from a source row and binds it to a target statement. The value goes through plain Java types, so the
 * two databases do not need the same driver types.
 */
object TransferValues {
  /** The value of the column [index] of the row of [rows]. [sqlType] is the [Types] constant of the column. */
  fun read(rows: ResultSet, index: Int, sqlType: Int): Any? {
    // SQLite keeps a date as text, which its driver cannot always read as a date. The text is then the value.
    val value: Any? = try {
      typed(rows, index, sqlType)
    }
    catch (e: java.sql.SQLException) {
      plain(rows.getObject(index))
    }
    return if (rows.wasNull()) null else value
  }

  private fun typed(rows: ResultSet, index: Int, sqlType: Int): Any? {
    return when (sqlType) {
      Types.BIT, Types.BOOLEAN -> rows.getBoolean(index)
      Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> rows.getLong(index)
      Types.DECIMAL, Types.NUMERIC -> rows.getBigDecimal(index)
      Types.REAL, Types.FLOAT, Types.DOUBLE -> rows.getDouble(index)
      Types.DATE -> rows.getDate(index)
      Types.TIME, Types.TIME_WITH_TIMEZONE -> rows.getTime(index)
      Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> rows.getTimestamp(index)
      Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> rows.getBytes(index)
      Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR, Types.NCHAR, Types.NVARCHAR, Types.LONGNVARCHAR, Types.CLOB, Types.NCLOB, Types.SQLXML -> rows.getString(index)
      else -> plain(rows.getObject(index))
    }
  }

  /**
   * The value of the column [index] of a SQLite row. SQLite keeps each value with its own storage class, so the type of
   * the first row does not hold for the next rows. The declared kind [kind] of the column gives a boolean or a decimal.
   */
  fun readSqlite(rows: ResultSet, index: Int, kind: GenericKind): Any? {
    val value = plain(rows.getObject(index)) ?: return null
    return when {
      kind == GenericKind.BOOLEAN && value is Number -> value.toLong() != 0L
      kind == GenericKind.DECIMAL && value is Number -> BigDecimal(value.toString())
      else -> value
    }
  }

  /** A reader of the columns of a source of [dialect]. [types] are the type texts of the columns, in their order. */
  fun reader(rows: ResultSet, dialect: JdbcDialect, types: List<String>): (Int) -> Any? {
    if (dialect == JdbcDialect.SQLITE) {
      val kinds = types.map { TypeMapping.parse(it, dialect).kind }
      return { index -> readSqlite(rows, index + 1, kinds[index]) }
    }
    val sqlTypes = types.indices.map { rows.metaData.getColumnType(it + 1) }
    val spatial = types.map { SpatialValues.reader(dialect, it) }
    return { index -> spatial[index]?.invoke(rows, index + 1) ?: read(rows, index + 1, sqlTypes[index]) }
  }

  /** A driver object as a plain Java value. An unknown object, for example a PostgreSQL array, becomes its text. */
  fun plain(value: Any?): Any? = when (value) {
    null, is String, is Number, is Boolean, is ByteArray, is java.util.Date, is java.time.temporal.Temporal -> value
    is Clob -> value.characterStream.use { it.readText() }
    is Blob -> value.getBytes(1, value.length().toInt())
    else -> value.toString()
  }

  /** Binds [value] as the parameter [index] of a column of the kind [kind] in [dialect]. */
  fun bind(statement: PreparedStatement, index: Int, value: Any?, kind: GenericKind, dialect: JdbcDialect) {
    if (value == null) {
      statement.setNull(index, nullType(kind, dialect))
      return
    }
    when {
      kind == GenericKind.BOOLEAN -> truth(value)?.let { statement.setBoolean(index, it) } ?: statement.setString(index, text(value))
      kind.isInteger -> integer(value)?.let { statement.setLong(index, it) } ?: statement.setString(index, text(value))
      kind == GenericKind.DECIMAL -> decimal(value)?.let { statement.setBigDecimal(index, it) } ?: statement.setString(index, text(value))
      kind == GenericKind.REAL || kind == GenericKind.DOUBLE ->
        (if (value is Boolean) (if (value) 1.0 else 0.0) else (value as? Number)?.toDouble() ?: text(value).trim().toDoubleOrNull())
          ?.let { statement.setDouble(index, it) } ?: statement.setString(index, text(value))
      kind.isTime -> bindTime(statement, index, value, kind, dialect)
      kind.isBinary -> statement.setBytes(index, value as? ByteArray ?: text(value).toByteArray())
      else -> statement.setString(index, text(value))
    }
  }

  private fun bindTime(statement: PreparedStatement, index: Int, value: Any, kind: GenericKind, dialect: JdbcDialect) {
    // SQLite has no time type. A text in ISO form sorts and compares well.
    if (dialect == JdbcDialect.SQLITE) {
      statement.setString(index, text(value))
      return
    }
    when (value) {
      is Timestamp -> when (kind) {
        GenericKind.DATE -> statement.setDate(index, java.sql.Date(value.time))
        GenericKind.TIME -> statement.setTime(index, java.sql.Time(value.time))
        else -> statement.setTimestamp(index, value)
      }
      is java.sql.Date -> if (kind == GenericKind.DATE) statement.setDate(index, value) else statement.setTimestamp(index, Timestamp(value.time))
      is java.sql.Time -> if (kind == GenericKind.TIME) statement.setTime(index, value) else statement.setString(index, value.toString())
      is java.util.Date -> statement.setTimestamp(index, Timestamp(value.time))
      else -> statement.setString(index, text(value))
    }
  }

  private fun nullType(kind: GenericKind, dialect: JdbcDialect): Int = when {
    kind == GenericKind.BOOLEAN -> if (dialect == JdbcDialect.ORACLE) Types.INTEGER else Types.BOOLEAN
    kind.isInteger -> Types.BIGINT
    kind == GenericKind.DECIMAL -> Types.NUMERIC
    kind == GenericKind.REAL || kind == GenericKind.DOUBLE -> Types.DOUBLE
    dialect == JdbcDialect.SQLITE -> Types.VARCHAR
    kind == GenericKind.DATE -> Types.DATE
    kind == GenericKind.TIME -> Types.TIME
    kind == GenericKind.TIMESTAMP || kind == GenericKind.TIMESTAMPTZ -> Types.TIMESTAMP
    kind.isBinary -> Types.VARBINARY
    else -> Types.VARCHAR
  }

  fun truth(value: Any): Boolean? = when (value) {
    is Boolean -> value
    is Number -> value.toDouble() != 0.0
    else -> when (value.toString().trim().lowercase()) {
      "1", "true", "t", "y", "yes", "on" -> true
      "0", "false", "f", "n", "no", "off" -> false
      else -> null
    }
  }

  private fun integer(value: Any): Long? = when (value) {
    is Boolean -> if (value) 1 else 0
    is Number -> value.toLong()
    else -> text(value).trim().let { it.toLongOrNull() ?: it.toBigDecimalOrNull()?.toLong() }
  }

  private fun decimal(value: Any): BigDecimal? = when (value) {
    is BigDecimal -> value
    is Boolean -> if (value) BigDecimal.ONE else BigDecimal.ZERO
    is Number -> value.toString().toBigDecimalOrNull()
    else -> text(value).trim().toBigDecimalOrNull()
  }

  /** The text of a value. A time has the ISO form with a space, as SQL writes it. */
  fun text(value: Any): String = when (value) {
    is String -> value
    is ByteArray -> String(value, Charsets.UTF_8)
    is Timestamp -> value.toLocalDateTime().toString().replace('T', ' ')
    is java.sql.Date, is java.sql.Time -> value.toString()
    is java.util.Date -> Timestamp(value.time).toLocalDateTime().toString().replace('T', ' ')
    else -> value.toString()
  }
}
