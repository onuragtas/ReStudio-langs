package dev.restudio.data.jdbc

import com.microsoft.sqlserver.jdbc.Geography
import com.microsoft.sqlserver.jdbc.SQLServerPreparedStatement
import com.microsoft.sqlserver.jdbc.SQLServerResultSet
import dev.restudio.data.geo.Geometry
import java.sql.PreparedStatement
import java.sql.ResultSet

/** Shows the geometry of a database as a WKT text with its SRID, for example `SRID=4326;POINT(29 41)`, and writes it back. */
internal object SpatialValues {
  private val MYSQL = setOf("geometry", "point", "linestring", "polygon", "multipoint", "multilinestring", "multipolygon", "geometrycollection", "geomcollection")
  private val COMMON = setOf("geometry", "geography")

  private fun isSpatial(dialect: JdbcDialect, typeName: String): Boolean {
    val name = name(typeName)
    return when (dialect) {
      JdbcDialect.POSTGRESQL, JdbcDialect.SQLSERVER -> name in COMMON
      JdbcDialect.MYSQL -> name in MYSQL
      JdbcDialect.ORACLE, JdbcDialect.SQLITE -> false
    }
  }

  private fun isGeography(typeName: String) = name(typeName) == "geography"

  /** The type can have a schema, quotes, and an SRID: `"public"."geometry"(Point,4326)`. */
  private fun name(typeName: String) = typeName.lowercase().substringBefore('(').trim().substringAfterLast('.').trim('"')

  /**
   * Reads a column with the type [typeName], or null when the type is not a geometry. The reader gives null for a NULL
   * and for a geometry that has no simple form, for example a curve. Then the cell shows the text of the driver.
   */
  fun reader(dialect: JdbcDialect, typeName: String): ((ResultSet, Int) -> String?)? {
    if (!isSpatial(dialect, typeName)) return null
    return when (dialect) {
      JdbcDialect.POSTGRESQL -> { rows, i -> Geometry.parse(rows.getString(i))?.text() }
      JdbcDialect.MYSQL -> { rows, i -> rows.getBytes(i)?.let(Geometry::fromMysql)?.text() }
      JdbcDialect.SQLSERVER -> if (isGeography(typeName)) { rows, i -> sqlServer(rows) { it.getGeography(i)?.let { value -> value.srid to value.toString() } } }
      else { rows, i -> sqlServer(rows) { it.getGeometry(i)?.let { value -> value.srid to value.toString() } } }
      else -> null
    }
  }

  private fun sqlServer(rows: ResultSet, read: (SQLServerResultSet) -> Pair<Int, String>?): String? {
    val (srid, text) = runCatching { read(rows.unwrap(SQLServerResultSet::class.java)) }.getOrNull() ?: return null
    return if (srid == 0) text else "SRID=$srid;$text"
  }

  /** The parameter for [value], or null when the database reads the text itself. PostGIS reads each form. */
  fun parameter(dialect: JdbcDialect, typeName: String, value: String): SqlValues.Value? {
    if (dialect == JdbcDialect.POSTGRESQL || !isSpatial(dialect, typeName)) return null
    val geometry = Geometry.parse(value) ?: return null
    // MySQL 8 reads the latitude first in a WKT with the SRID 4326. The stored form has no such rule.
    if (dialect == JdbcDialect.MYSQL) return SqlValues.Value(java.util.HexFormat.of().formatHex(geometry.mysql()), "UNHEX(?)")
    val isGeography = isGeography(typeName)
    val srid = if (geometry.srid == 0 && isGeography) Geometry.WGS84 else geometry.srid
    return SqlValues.Value(geometry.wkt(), "${if (isGeography) "geography" else "geometry"}::STGeomFromText(?, $srid)")
  }

  /** Binds the text of [reader] to a plain `?` of a column with the type [typeName]. False when the column or the text is no geometry. */
  fun bind(statement: PreparedStatement, index: Int, dialect: JdbcDialect, typeName: String, value: Any?): Boolean {
    if (value !is String || dialect == JdbcDialect.POSTGRESQL || !isSpatial(dialect, typeName)) return false
    val geometry = Geometry.parse(value) ?: return false
    if (dialect == JdbcDialect.MYSQL) {
      statement.setBytes(index, geometry.mysql())
      return true
    }
    val target = statement.unwrap(SQLServerPreparedStatement::class.java)
    if (isGeography(typeName)) target.setGeography(index, Geography.STGeomFromText(geometry.wkt(), geometry.srid.takeIf { it != 0 } ?: Geometry.WGS84))
    else target.setGeometry(index, com.microsoft.sqlserver.jdbc.Geometry.STGeomFromText(geometry.wkt(), geometry.srid))
    return true
  }

  /** The SQL literal of the text of [reader], or null when the text itself is right. */
  fun literal(dialect: JdbcDialect, typeName: String, value: Any?): String? =
    (value as? String)?.let { parameter(dialect, typeName, it) }?.let { it.placeholder.replace("?", "'${it.text}'") }
}
