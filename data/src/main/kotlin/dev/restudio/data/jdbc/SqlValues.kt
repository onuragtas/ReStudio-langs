package dev.restudio.data.jdbc

import dev.restudio.data.types.ColumnKind
import dev.restudio.data.types.ColumnType
import dev.restudio.data.types.Temporal
import dev.restudio.data.types.ValueCheck
import java.sql.Types

/**
 * Turns the text of a cell into the parameter of a statement.
 *
 * Oracle and SQL Server read a date text by a setting of the session or of the login. The parameter has a form that
 * does not depend on it.
 */
internal object SqlValues {
  /** [placeholder] is the SQL for the parameter. A [bit] goes as a Java boolean. A null text has the [nullType] of JDBC. */
  data class Value(val text: String?, val placeholder: String = "?", val bit: Boolean? = null, val nullType: Int = Types.NULL)

  private val OFFSET = Regex("""([+-])(\d{1,2}):?(\d{2})?.*""")

  fun of(dialect: JdbcDialect, type: ColumnType?, value: String?): Value {
    if (type == null) return Value(value)
    if (value == null) {
      // The driver of SQL Server sends an untyped null as VARBINARY, and the server does not convert it to a FLOAT or a DATE.
      return if (dialect == JdbcDialect.SQLSERVER && type.kind != ColumnKind.OTHER) Value(null, nullType = Types.VARCHAR) else Value(null)
    }
    return SpatialValues.parameter(dialect, type.name, value) ?: when {
      type.kind == ColumnKind.BOOLEAN && !type.loose -> boolean(dialect, type, value)
      // SQL Server does not read an exponent in a decimal.
      dialect == JdbcDialect.SQLSERVER && type.kind == ColumnKind.DECIMAL -> Value(value.trim().toBigDecimalOrNull()?.toPlainString() ?: value)
      type.kind != ColumnKind.TIMESTAMP -> Value(value)
      dialect == JdbcDialect.ORACLE -> Temporal.parse(value)?.let { oracle(type, it) } ?: Value(value)
      // DATETIME reads "2026-12-13 10:20:30" by the language of the login. With the "T", the form is always the same.
      dialect == JdbcDialect.SQLSERVER && type.name.endsWith("datetime") -> Value(Temporal.parse(value)?.text("T") ?: value)
      // MySQL reads only an offset with numbers.
      dialect == JdbcDialect.MYSQL -> Value(Temporal.parse(value)?.takeIf { it.zone == "Z" }?.copy(zone = "+00:00")?.text() ?: value)
      else -> Value(value)
    }
  }

  private fun boolean(dialect: JdbcDialect, type: ColumnType, value: String): Value {
    val truth = ValueCheck.boolean(value) ?: return Value(value)
    val text = if (truth) type.trueText else type.falseText
    return Value(text, bit = truth.takeIf { dialect == JdbcDialect.MYSQL && type.name == "bit" })
  }

  private fun oracle(type: ColumnType, value: Temporal): Value {
    val date = value.date ?: return Value(value.text())
    val time = value.time ?: java.time.LocalTime.MIDNIGHT
    // A DATE has no fraction, and the driver shows ".0" for some values.
    if (type.name == "date") return Value(value.copy(time = time, fraction = "", zone = null).text(), "TO_DATE(?, 'YYYY-MM-DD HH24:MI:SS')")
    val text = Temporal(date, time, value.fraction.ifEmpty { "0" }, null).text()
    val zone = value.zone ?: return Value(text, "TO_TIMESTAMP(?, 'YYYY-MM-DD HH24:MI:SS.FF9')")
    val offset = if (zone == "Z") "+00:00" else OFFSET.matchEntire(zone)?.destructured?.let { (sign, hours, minutes) -> sign + hours.padStart(2, '0') + ":" + minutes.ifEmpty { "00" } }
    return if (offset != null) Value("$text $offset", "TO_TIMESTAMP_TZ(?, 'YYYY-MM-DD HH24:MI:SS.FF9 TZH:TZM')")
    else Value("$text $zone", "TO_TIMESTAMP_TZ(?, 'YYYY-MM-DD HH24:MI:SS.FF9 TZR')")
  }
}
