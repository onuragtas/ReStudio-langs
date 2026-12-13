package dev.restudio.data.transfer

import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.schema.ColumnDef
import dev.restudio.data.schema.ForeignKeyDef
import dev.restudio.data.schema.IndexDef
import dev.restudio.data.schema.TableDef

/** The kinds of column values that all SQL dialects know. A copy between dialects goes through them. */
enum class GenericKind {
  BOOLEAN, TINYINT, SMALLINT, INTEGER, BIGINT, DECIMAL, REAL, DOUBLE,
  CHAR, VARCHAR, TEXT, DATE, TIME, TIMESTAMP, TIMESTAMPTZ, BINARY, BLOB, JSON, UUID,

  /** A type that the mapping does not know, for example a PostgreSQL enum. Another dialect gets a text column. */
  OTHER;

  val isInteger: Boolean get() = this == TINYINT || this == SMALLINT || this == INTEGER || this == BIGINT
  val isNumber: Boolean get() = isInteger || this == DECIMAL || this == REAL || this == DOUBLE
  val isText: Boolean get() = this == CHAR || this == VARCHAR || this == TEXT
  val isTime: Boolean get() = this == DATE || this == TIME || this == TIMESTAMP || this == TIMESTAMPTZ
  val isBinary: Boolean get() = this == BINARY || this == BLOB
}

/** A column type without its dialect. [length] is the length or the precision; [scale] is the digits after the point. */
data class GenericType(val kind: GenericKind, val length: Int? = null, val scale: Int? = null)

/**
 * Maps the column types of one SQL dialect to another dialect. The same dialect keeps the type text as it is.
 *
 * The mapping reads the type text of [dev.restudio.data.schema.SchemaReader], for example `varchar(40)`,
 * `int unsigned` or `NUMBER(10,2)`.
 */
object TypeMapping {
  /** The generic type of the type text [type] of [dialect]. */
  fun parse(type: String, dialect: JdbcDialect): GenericType {
    val text = type.trim().lowercase()
    val unsigned = "unsigned" in text
    val base = text.substringBefore('(').replace(" unsigned", "").replace(" zerofill", "").trim()
    val args = Regex("""\(([^)]*)\)""").find(text)?.groupValues?.get(1)?.split(',')?.map { it.trim() }.orEmpty()
    val first = args.firstOrNull()?.toIntOrNull()
    val second = args.getOrNull(1)?.toIntOrNull()
    val max = args.firstOrNull() == "max"
    fun sized(kind: GenericKind) = if (max) GenericType(GenericKind.TEXT) else GenericType(kind, first)
    if (text.endsWith("[]") || dialect == JdbcDialect.POSTGRESQL && base.startsWith("_")) return GenericType(GenericKind.OTHER)
    if (dialect == JdbcDialect.SQLITE) return sqlite(base, first, second)
    return when (base) {
      "bool", "boolean" -> GenericType(GenericKind.BOOLEAN)
      "bit" -> if (dialect == JdbcDialect.SQLSERVER || first == null || first == 1) GenericType(GenericKind.BOOLEAN) else GenericType(GenericKind.BIGINT)
      "tinyint" -> when {
        dialect == JdbcDialect.MYSQL && first == 1 -> GenericType(GenericKind.BOOLEAN)
        unsigned || dialect == JdbcDialect.SQLSERVER -> GenericType(GenericKind.SMALLINT)
        else -> GenericType(GenericKind.TINYINT)
      }
      "smallint", "int2", "year" -> GenericType(if (unsigned) GenericKind.INTEGER else GenericKind.SMALLINT)
      "mediumint", "int", "integer", "int4", "serial", "smallserial" -> GenericType(if (unsigned) GenericKind.BIGINT else GenericKind.INTEGER)
      "bigint", "int8", "bigserial" -> if (unsigned) GenericType(GenericKind.DECIMAL, 20, 0) else GenericType(GenericKind.BIGINT)
      "number" -> oracleNumber(first, second)
      "decimal", "numeric", "dec" -> GenericType(GenericKind.DECIMAL, first, second)
      "money", "smallmoney" -> GenericType(GenericKind.DECIMAL, 19, 4)
      "real", "float4", "binary_float" -> GenericType(GenericKind.REAL)
      "float" -> if (dialect == JdbcDialect.MYSQL || first != null && first <= 24) GenericType(GenericKind.REAL) else GenericType(GenericKind.DOUBLE)
      "double", "double precision", "float8", "binary_double" -> GenericType(GenericKind.DOUBLE)
      "char", "character", "nchar", "bpchar" -> sized(GenericKind.CHAR)
      "varchar", "character varying", "nvarchar", "varchar2", "nvarchar2", "string" ->
        if (first == null && !max) GenericType(GenericKind.TEXT) else sized(GenericKind.VARCHAR)
      "text", "tinytext", "mediumtext", "longtext", "clob", "nclob", "ntext", "long", "citext", "xml", "name" -> GenericType(GenericKind.TEXT)
      "enum", "set" -> GenericType(GenericKind.VARCHAR, 255)
      "date" -> GenericType(if (dialect == JdbcDialect.ORACLE) GenericKind.TIMESTAMP else GenericKind.DATE)
      "time", "timetz", "time with time zone", "time without time zone" -> GenericType(GenericKind.TIME)
      "timestamp", "datetime", "datetime2", "smalldatetime", "timestamp without time zone" ->
        if ("with time zone" in text && "without" !in text) GenericType(GenericKind.TIMESTAMPTZ) else GenericType(GenericKind.TIMESTAMP)
      "timestamptz", "timestamp with time zone", "datetimeoffset" -> GenericType(GenericKind.TIMESTAMPTZ)
      "binary", "varbinary", "raw" -> if (max || first == null) GenericType(GenericKind.BLOB) else GenericType(GenericKind.BINARY, first)
      "bytea", "blob", "tinyblob", "mediumblob", "longblob", "image", "long raw" -> GenericType(GenericKind.BLOB)
      "json", "jsonb" -> GenericType(GenericKind.JSON)
      "uuid", "uniqueidentifier" -> GenericType(GenericKind.UUID)
      else -> when {
        // Oracle writes the time zone after the precision: TIMESTAMP(6) WITH TIME ZONE.
        base.startsWith("timestamp") && "time zone" in text && "local" !in text -> GenericType(GenericKind.TIMESTAMPTZ)
        base.startsWith("timestamp") -> GenericType(GenericKind.TIMESTAMP)
        base.startsWith("interval") -> GenericType(GenericKind.VARCHAR, 64)
        else -> GenericType(GenericKind.OTHER)
      }
    }
  }

  /** SQLite uses the rules of its type affinity, so any type text has a meaning. */
  private fun sqlite(base: String, first: Int?, second: Int?): GenericType = when {
    base == "bool" || base == "boolean" -> GenericType(GenericKind.BOOLEAN)
    base == "date" -> GenericType(GenericKind.DATE)
    base == "time" -> GenericType(GenericKind.TIME)
    base == "datetime" || base.startsWith("timestamp") -> GenericType(GenericKind.TIMESTAMP)
    base == "json" -> GenericType(GenericKind.JSON)
    "int" in base -> GenericType(if (base == "int" || base == "mediumint") GenericKind.INTEGER else if (base == "smallint") GenericKind.SMALLINT else GenericKind.BIGINT)
    "char" in base || "clob" in base || "text" in base -> if (first != null && "text" !in base) GenericType(GenericKind.VARCHAR, first) else GenericType(GenericKind.TEXT)
    base.isEmpty() -> GenericType(GenericKind.TEXT)
    "blob" in base -> GenericType(GenericKind.BLOB)
    "real" in base || "floa" in base || "doub" in base -> GenericType(GenericKind.DOUBLE)
    else -> GenericType(GenericKind.DECIMAL, first, second)
  }

  private fun oracleNumber(precision: Int?, scale: Int?): GenericType = when {
    precision == null -> GenericType(GenericKind.DECIMAL)
    scale != null && scale > 0 -> GenericType(GenericKind.DECIMAL, precision, scale)
    precision == 1 -> GenericType(GenericKind.BOOLEAN)
    precision < 5 -> GenericType(GenericKind.SMALLINT)
    precision < 10 -> GenericType(GenericKind.INTEGER)
    precision < 19 -> GenericType(GenericKind.BIGINT)
    else -> GenericType(GenericKind.DECIMAL, precision, 0)
  }

  /** The type text of [type] in [dialect]. */
  fun render(type: GenericType, dialect: JdbcDialect): String {
    val n = type.length
    val s = type.scale
    return when (dialect) {
      JdbcDialect.POSTGRESQL -> when (type.kind) {
        GenericKind.BOOLEAN -> "boolean"
        GenericKind.TINYINT, GenericKind.SMALLINT -> "smallint"
        GenericKind.INTEGER -> "integer"
        GenericKind.BIGINT -> "bigint"
        GenericKind.DECIMAL -> decimal("numeric", n, s, 1000, 1000)
        GenericKind.REAL -> "real"
        GenericKind.DOUBLE -> "double precision"
        GenericKind.CHAR -> if (n != null) "char($n)" else "char(1)"
        GenericKind.VARCHAR -> if (n != null && n <= PG_MAX_VARCHAR) "varchar($n)" else "text"
        GenericKind.TEXT, GenericKind.OTHER -> "text"
        GenericKind.DATE -> "date"
        GenericKind.TIME -> "time"
        GenericKind.TIMESTAMP -> "timestamp"
        GenericKind.TIMESTAMPTZ -> "timestamptz"
        GenericKind.BINARY, GenericKind.BLOB -> "bytea"
        GenericKind.JSON -> "jsonb"
        GenericKind.UUID -> "uuid"
      }
      JdbcDialect.MYSQL -> when (type.kind) {
        GenericKind.BOOLEAN -> "tinyint(1)"
        GenericKind.TINYINT -> "tinyint"
        GenericKind.SMALLINT -> "smallint"
        GenericKind.INTEGER -> "int"
        GenericKind.BIGINT -> "bigint"
        GenericKind.DECIMAL -> if (n == null) "decimal(38,10)" else decimal("decimal", n, s, 65, 30)
        GenericKind.REAL -> "float"
        GenericKind.DOUBLE -> "double"
        GenericKind.CHAR -> if (n == null) "char(1)" else if (n <= 255) "char($n)" else "text"
        GenericKind.VARCHAR -> if (n == null) "longtext" else if (n <= MYSQL_MAX_VARCHAR) "varchar($n)" else "longtext"
        GenericKind.TEXT, GenericKind.OTHER -> "longtext"
        GenericKind.DATE -> "date"
        GenericKind.TIME -> "time"
        GenericKind.TIMESTAMP, GenericKind.TIMESTAMPTZ -> "datetime(6)"
        GenericKind.BINARY -> if (n != null && n <= MYSQL_MAX_VARCHAR) "varbinary($n)" else "longblob"
        GenericKind.BLOB -> "longblob"
        GenericKind.JSON -> "json"
        GenericKind.UUID -> "char(36)"
      }
      JdbcDialect.SQLITE -> when (type.kind) {
        GenericKind.BOOLEAN -> "BOOLEAN"
        GenericKind.TINYINT, GenericKind.SMALLINT, GenericKind.INTEGER, GenericKind.BIGINT -> "INTEGER"
        GenericKind.DECIMAL -> "NUMERIC"
        GenericKind.REAL, GenericKind.DOUBLE -> "REAL"
        GenericKind.CHAR, GenericKind.VARCHAR -> if (n != null) "VARCHAR($n)" else "TEXT"
        GenericKind.TEXT, GenericKind.JSON, GenericKind.UUID, GenericKind.OTHER -> "TEXT"
        GenericKind.DATE -> "DATE"
        GenericKind.TIME -> "TIME"
        GenericKind.TIMESTAMP, GenericKind.TIMESTAMPTZ -> "DATETIME"
        GenericKind.BINARY, GenericKind.BLOB -> "BLOB"
      }
      JdbcDialect.ORACLE -> when (type.kind) {
        GenericKind.BOOLEAN -> "NUMBER(1)"
        GenericKind.TINYINT, GenericKind.SMALLINT -> "NUMBER(5)"
        GenericKind.INTEGER -> "NUMBER(10)"
        GenericKind.BIGINT -> "NUMBER(19)"
        GenericKind.DECIMAL -> if (n == null) "NUMBER" else decimal("NUMBER", n, s, 38, 38)
        GenericKind.REAL -> "BINARY_FLOAT"
        GenericKind.DOUBLE -> "BINARY_DOUBLE"
        GenericKind.CHAR -> if (n != null && n <= 2000) "CHAR($n CHAR)" else "CHAR(1 CHAR)"
        GenericKind.VARCHAR -> if (n != null && n <= ORACLE_MAX_VARCHAR) "VARCHAR2($n CHAR)" else "CLOB"
        GenericKind.TEXT, GenericKind.JSON, GenericKind.OTHER -> "CLOB"
        GenericKind.DATE -> "DATE"
        GenericKind.TIME -> "VARCHAR2(20 CHAR)"
        GenericKind.TIMESTAMP -> "TIMESTAMP"
        GenericKind.TIMESTAMPTZ -> "TIMESTAMP WITH TIME ZONE"
        GenericKind.BINARY -> if (n != null && n <= 2000) "RAW($n)" else "BLOB"
        GenericKind.BLOB -> "BLOB"
        GenericKind.UUID -> "VARCHAR2(36 CHAR)"
      }
      JdbcDialect.SQLSERVER -> when (type.kind) {
        GenericKind.BOOLEAN -> "bit"
        GenericKind.TINYINT, GenericKind.SMALLINT -> "smallint"
        GenericKind.INTEGER -> "int"
        GenericKind.BIGINT -> "bigint"
        GenericKind.DECIMAL -> if (n == null) "decimal(38,10)" else decimal("decimal", n, s, 38, 38)
        GenericKind.REAL -> "real"
        GenericKind.DOUBLE -> "float"
        GenericKind.CHAR -> if (n != null && n <= SQLSERVER_MAX_NVARCHAR) "nchar($n)" else "nchar(1)"
        GenericKind.VARCHAR -> if (n != null && n <= SQLSERVER_MAX_NVARCHAR) "nvarchar($n)" else "nvarchar(max)"
        GenericKind.TEXT, GenericKind.JSON, GenericKind.OTHER -> "nvarchar(max)"
        GenericKind.DATE -> "date"
        GenericKind.TIME -> "time"
        GenericKind.TIMESTAMP -> "datetime2"
        GenericKind.TIMESTAMPTZ -> "datetimeoffset"
        GenericKind.BINARY -> if (n != null && n <= 8000) "varbinary($n)" else "varbinary(max)"
        GenericKind.BLOB -> "varbinary(max)"
        GenericKind.UUID -> "uniqueidentifier"
      }
    }
  }

  private fun decimal(name: String, precision: Int?, scale: Int?, maxPrecision: Int, maxScale: Int): String {
    if (precision == null) return name
    val p = precision.coerceIn(1, maxPrecision)
    val s = (scale ?: 0).coerceIn(0, minOf(maxScale, p))
    return if (s > 0) "$name($p,$s)" else "$name($p)"
  }

  /** The type text of [type] of the dialect [from] in the dialect [to]. */
  fun map(type: String, from: JdbcDialect, to: JdbcDialect): String = if (from == to) type else render(parse(type, from), to)

  /**
   * The column of [column] for the dialect [to]. Another dialect gets the mapped type and only a default that it can
   * read: a number, a text, a boolean or the current time. A PostgreSQL serial column becomes an identity column.
   */
  fun mapColumn(column: ColumnDef, from: JdbcDialect, to: JdbcDialect): ColumnDef {
    // A sequence default names a sequence of the source schema, which the target does not have.
    if (from == to) return if (column.default?.contains("nextval(", ignoreCase = true) == true) column.copy(default = null, autoIncrement = true) else column
    val generic = parse(column.type, from)
    val serial = from == JdbcDialect.POSTGRESQL && column.type.trim().lowercase().endsWith("serial")
    return column.copy(
      type = render(generic, to),
      default = if (serial) null else mapDefault(column.default, generic.kind, to),
      autoIncrement = column.autoIncrement || serial,
    )
  }

  /** The default [default] for the dialect [to], or null when the dialect cannot read it. */
  fun mapDefault(default: String?, kind: GenericKind, to: JdbcDialect): String? {
    val text = default?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    // MySQL takes no literal default for a text, a binary or a JSON column.
    if (to == JdbcDialect.MYSQL && (kind == GenericKind.TEXT || kind == GenericKind.OTHER || kind == GenericKind.JSON || kind.isBinary)) return null
    // PostgreSQL adds a cast to a literal: 'new'::character varying.
    val plain = text.replace(Regex("""::[\w\s]+(\[\])?$"""), "").removeSurrounding("(", ")").trim()
    return when {
      NUMBER.matches(plain) -> if (kind == GenericKind.BOOLEAN && to == JdbcDialect.POSTGRESQL) (plain != "0").toString() else plain
      plain.equals("true", ignoreCase = true) || plain.equals("false", ignoreCase = true) || plain == "b'1'" || plain == "b'0'" -> {
        val value = plain.equals("true", ignoreCase = true) || plain == "b'1'"
        if (to == JdbcDialect.POSTGRESQL) value.toString() else if (value) "1" else "0"
      }
      LITERAL.matches(plain) -> plain
      plain.uppercase() in NOW -> if (kind == GenericKind.TIMESTAMP || kind == GenericKind.TIMESTAMPTZ) "CURRENT_TIMESTAMP" else null
      else -> null
    }
  }

  /**
   * The table [table] for the dialect [to] in the target schema [schema]. The foreign keys stay only when they point to
   * a table of [created]. Their names go, because some databases need a name that is unique in the whole database.
   * An index of a source with table-wide index names gets the table name as a prefix for the same reason.
   */
  fun mapTable(table: TableDef, from: JdbcDialect, to: JdbcDialect, schema: String?, created: Set<String> = emptySet()): TableDef {
    val prefixIndexes = from != to && (from == JdbcDialect.MYSQL || from == JdbcDialect.SQLSERVER)
    return TableDef(
      name = table.name,
      schema = schema,
      columns = table.columns.map { mapColumn(it, from, to) },
      foreignKeys = table.foreignKeys.filter { it.refTable in created || it.refTable == table.name }
        .map { ForeignKeyDef(null, it.columns, schema, it.refTable, it.refColumns, it.onDelete) },
      indexes = table.indexes.map { index ->
        if (prefixIndexes && !index.name.startsWith(table.name)) IndexDef("${table.name}_${index.name}", index.columns, index.unique) else index
      },
      comment = table.comment,
    )
  }

  private val NUMBER = Regex("""-?\d+(\.\d+)?""")
  private val LITERAL = Regex("""'([^']|'')*'""")
  private val NOW = setOf("CURRENT_TIMESTAMP", "NOW()", "CURRENT_TIMESTAMP()", "GETDATE()", "SYSDATE", "SYSTIMESTAMP", "LOCALTIMESTAMP")
  private const val PG_MAX_VARCHAR = 10_485_760
  private const val MYSQL_MAX_VARCHAR = 16_383
  private const val ORACLE_MAX_VARCHAR = 4000
  private const val SQLSERVER_MAX_NVARCHAR = 4000
}
