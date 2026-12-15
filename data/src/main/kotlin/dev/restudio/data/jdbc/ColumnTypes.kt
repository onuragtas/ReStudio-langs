package dev.restudio.data.jdbc

import dev.restudio.data.types.ColumnKind
import dev.restudio.data.types.ColumnType
import dev.restudio.data.types.TextLength
import java.math.BigInteger

/** The size from which a driver means "no limit". SQLite gives 2,000,000,000 and other drivers give [Int.MAX_VALUE]. */
internal const val UNLIMITED_SIZE: Int = 2_000_000_000

/** Finds the [ColumnType] of a column from the metadata of the driver. The name decides, because the drivers give different type codes. */
internal object ColumnTypes {
  private val INFINITY = setOf("infinity", "-infinity")
  private val NAN = INFINITY + setOf("nan", "inf", "-inf")
  private val ZERO_DATES = setOf("0000-00-00", "0000-00-00 00:00:00")
  private val PRECISION = Regex("""\(\s*(\d+)\s*(?:,\s*(-?\d+)\s*)?\)""")

  /** [size] and [scale] are `COLUMN_SIZE` and `DECIMAL_DIGITS` of the driver. */
  fun of(dialect: JdbcDialect, typeName: String, size: Int, scale: Int): ColumnType {
    val full = typeName.lowercase()
    val name = full.replace(PRECISION, "").removeSuffix(" identity").trim()
    return when (dialect) {
      JdbcDialect.POSTGRESQL -> postgres(name, size, scale)
      JdbcDialect.MYSQL -> mysql(name, size, scale)
      JdbcDialect.SQLITE -> sqlite(full)
      JdbcDialect.ORACLE -> oracle(name, size, scale)
      JdbcDialect.SQLSERVER -> sqlServer(name, size, scale)
    }
  }

  /** An array has the name of its element with a "_" before it. The driver gives the size of the element. */
  fun array(typeName: String, size: Int, scale: Int): ColumnType {
    val element = postgres(typeName.lowercase().removePrefix("_"), size, scale)
    return ColumnType(ColumnKind.ARRAY, "${element.name}[]", element = element)
  }

  private fun postgres(name: String, size: Int, scale: Int): ColumnType = when (name) {
    "int2", "smallserial" -> signed(name, 16)
    "int4", "serial" -> signed(name, 32)
    "int8", "bigserial" -> signed(name, 64)
    // Without a precision, the driver gives a size that no column can have.
    "numeric" -> (if (size in 1..MAX_POSTGRES_PRECISION) decimal(name, size, scale) else ColumnType(ColumnKind.DECIMAL, name)).copy(words = NAN)
    "float4", "float8" -> ColumnType(ColumnKind.FLOAT, name, words = NAN)
    "bool" -> ColumnType(ColumnKind.BOOLEAN, "boolean", trueText = "t", falseText = "f")
    "date" -> ColumnType(ColumnKind.DATE, name, words = INFINITY)
    "time" -> ColumnType(ColumnKind.TIME, name, words = setOf("24:00:00"))
    "timetz" -> ColumnType(ColumnKind.TIME, name, zone = true)
    "timestamp" -> ColumnType(ColumnKind.TIMESTAMP, name, words = INFINITY)
    "timestamptz" -> ColumnType(ColumnKind.TIMESTAMP, name, zone = true, words = INFINITY)
    "json", "jsonb" -> ColumnType(ColumnKind.JSON, name)
    "varchar", "bpchar" -> text(name.replace("bpchar", "char"), size, MAX_POSTGRES_LENGTH)
    "text", "name" -> ColumnType(ColumnKind.TEXT, name)
    else -> ColumnType(ColumnKind.OTHER, name)
  }

  private fun mysql(name: String, size: Int, scale: Int): ColumnType {
    val unsigned = "unsigned" in name
    val base = name.substringBefore(' ')
    return when (base) {
      // TINYINT(1) is the boolean of MySQL. It can hold other small numbers too.
      "tinyint" -> if (size == 1 && !unsigned) signed(name, 8).copy(kind = ColumnKind.BOOLEAN, name = "boolean") else whole(name, 8, unsigned)
      "bool", "boolean" -> signed(name, 8).copy(kind = ColumnKind.BOOLEAN)
      "bit" -> if (size == 1) ColumnType(ColumnKind.BOOLEAN, name, trueText = "true", falseText = "false") else ColumnType(ColumnKind.OTHER, name)
      "smallint" -> whole(name, 16, unsigned)
      "mediumint" -> whole(name, 24, unsigned)
      "int", "integer" -> whole(name, 32, unsigned)
      "bigint" -> whole(name, 64, unsigned)
      "year" -> ColumnType(ColumnKind.INTEGER, name, min = BigInteger.ZERO, max = BigInteger.valueOf(2155))
      "decimal", "numeric" -> decimal(name, size, scale)
      "float", "double", "real" -> ColumnType(ColumnKind.FLOAT, name)
      "date" -> ColumnType(ColumnKind.DATE, name, words = ZERO_DATES)
      // A TIME of MySQL is a duration up to 838 hours, so the database checks it.
      "time" -> ColumnType(ColumnKind.OTHER, name)
      "datetime", "timestamp" -> ColumnType(ColumnKind.TIMESTAMP, name, zone = true, words = ZERO_DATES)
      "json" -> ColumnType(ColumnKind.JSON, name)
      "char", "varchar" -> text(name, size, MAX_MYSQL_LENGTH)
      "tinytext", "text", "mediumtext", "longtext" -> ColumnType(ColumnKind.TEXT, name)
      else -> ColumnType(ColumnKind.OTHER, name)
    }
  }

  /** SQLite keeps the declared type as a text. The rules follow its type affinity. */
  private fun sqlite(name: String): ColumnType {
    val kind = when {
      "bool" in name -> ColumnKind.BOOLEAN
      "int" in name && "interval" !in name && "point" !in name -> ColumnKind.INTEGER
      "timestamp" in name || "datetime" in name -> ColumnKind.TIMESTAMP
      name.startsWith("date") -> ColumnKind.DATE
      name.startsWith("time") -> ColumnKind.TIME
      "json" in name -> ColumnKind.JSON
      "real" in name || "floa" in name || "doub" in name -> ColumnKind.FLOAT
      "numeric" in name || "decimal" in name -> ColumnKind.DECIMAL
      "char" in name || "clob" in name || "text" in name -> ColumnKind.TEXT
      else -> ColumnKind.OTHER
    }
    return ColumnType(kind, name, loose = true)
  }

  private fun oracle(name: String, size: Int, scale: Int): ColumnType = when {
    // NUMBER without a precision has the scale -127. FLOAT is a NUMBER with a binary precision.
    name == "number" -> when {
      size !in 1..MAX_ORACLE_PRECISION || scale == ORACLE_NO_SCALE -> ColumnType(ColumnKind.DECIMAL, name)
      scale == 0 -> ColumnType(ColumnKind.INTEGER, name, integerDigits = size)
      else -> decimal(name, size, scale)
    }
    name == "float" || name.startsWith("binary_") -> ColumnType(ColumnKind.FLOAT, name, words = if (name == "float") emptySet() else NAN)
    name == "boolean" -> ColumnType(ColumnKind.BOOLEAN, name, trueText = "true", falseText = "false")
    // A DATE of Oracle has a time.
    name == "date" -> ColumnType(ColumnKind.TIMESTAMP, name)
    name.startsWith("timestamp") -> ColumnType(ColumnKind.TIMESTAMP, name, zone = "zone" in name)
    name == "json" -> ColumnType(ColumnKind.JSON, name)
    // The limit is in bytes or in characters. [withBytes] adds the limit in bytes.
    name == "nchar" || name == "nvarchar2" -> text(name, size, MAX_ORACLE_LENGTH, TextLength.Unit.UTF16, cutsSpaces = false).copy(emptyIsNull = true)
    name == "char" || name == "varchar2" || name == "varchar" -> text(name, size, MAX_ORACLE_LENGTH, cutsSpaces = false).copy(emptyIsNull = true)
    "char" in name || "clob" in name -> ColumnType(ColumnKind.TEXT, name)
    else -> ColumnType(ColumnKind.OTHER, name)
  }

  private fun sqlServer(name: String, size: Int, scale: Int): ColumnType = when (name) {
    "bit" -> ColumnType(ColumnKind.BOOLEAN, name)
    "tinyint" -> whole(name, 8, unsigned = true)
    "smallint" -> signed(name, 16)
    "int" -> signed(name, 32)
    "bigint" -> signed(name, 64)
    "decimal", "numeric" -> decimal(name, size, scale)
    "money", "smallmoney" -> ColumnType(ColumnKind.DECIMAL, name, scale = 4)
    "float", "real" -> ColumnType(ColumnKind.FLOAT, name)
    "date" -> ColumnType(ColumnKind.DATE, name)
    "time" -> ColumnType(ColumnKind.TIME, name)
    "datetime", "datetime2", "smalldatetime" -> ColumnType(ColumnKind.TIMESTAMP, name)
    "datetimeoffset" -> ColumnType(ColumnKind.TIMESTAMP, name, zone = true)
    "json" -> ColumnType(ColumnKind.JSON, name)
    // A VARCHAR has a limit in bytes of its code page. No text has fewer bytes than UTF-16 units, so this check is never too strict.
    "char", "varchar", "nchar", "nvarchar" -> text(name, size, MAX_SQLSERVER_LENGTH, TextLength.Unit.UTF16)
    "text", "ntext" -> ColumnType(ColumnKind.TEXT, name)
    else -> ColumnType(ColumnKind.OTHER, name)
  }

  /** Adds the limit in bytes of an Oracle text. [bytes] is `CHAR_OCTET_LENGTH`. It is right only for a database with UTF-8. */
  fun withBytes(type: ColumnType, bytes: Int): ColumnType =
    if (type.length == null || type.length.unit != TextLength.Unit.CHARACTERS || bytes <= 0) type else type.copy(length = type.length.copy(maxBytes = bytes))

  /** A [size] above [max] means that the column has no limit. */
  private fun text(name: String, size: Int, max: Int, unit: TextLength.Unit = TextLength.Unit.CHARACTERS, cutsSpaces: Boolean = true): ColumnType =
    if (size in 1..max) ColumnType(ColumnKind.TEXT, "$name($size)", length = TextLength(size, unit, cutsSpaces = cutsSpaces)) else ColumnType(ColumnKind.TEXT, name)

  private fun decimal(name: String, size: Int, scale: Int) = ColumnType(ColumnKind.DECIMAL, "$name($size,$scale)", integerDigits = size - scale, scale = scale)

  private fun signed(name: String, bits: Int): ColumnType {
    val limit = BigInteger.ONE.shiftLeft(bits - 1)
    return ColumnType(ColumnKind.INTEGER, name, min = -limit, max = limit - BigInteger.ONE)
  }

  private fun whole(name: String, bits: Int, unsigned: Boolean): ColumnType =
    if (unsigned) ColumnType(ColumnKind.INTEGER, name, min = BigInteger.ZERO, max = BigInteger.ONE.shiftLeft(bits) - BigInteger.ONE) else signed(name, bits)

  private const val MAX_POSTGRES_PRECISION = 1000
  private const val MAX_POSTGRES_LENGTH = 10_485_760
  private const val MAX_MYSQL_LENGTH = 65_535
  private const val MAX_ORACLE_LENGTH = 32_767
  private const val MAX_SQLSERVER_LENGTH = 8_000
  private const val MAX_ORACLE_PRECISION = 38
  private const val ORACLE_NO_SCALE = -127
}
