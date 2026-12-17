package dev.restudio.data.geo

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The types of the OGC standard. The order gives the number in WKB, from 1. */
enum class GeometryType(val json: String) {
  POINT("Point"), LINESTRING("LineString"), POLYGON("Polygon"), MULTIPOINT("MultiPoint"), MULTILINESTRING("MultiLineString"),
  MULTIPOLYGON("MultiPolygon"), GEOMETRYCOLLECTION("GeometryCollection");

  /** The type of the parts, or null for a collection that can have all types. */
  val part: GeometryType?
    get() = when (this) {
      POLYGON, MULTILINESTRING -> LINESTRING
      MULTIPOINT -> POINT
      MULTIPOLYGON -> POLYGON
      else -> null
    }
}

/**
 * A geometry value of a database. A point and a line have [points], and the other types have [parts]. The parts of a
 * polygon are its rings. A point is `x, y`, with `z` and `m` when the geometry has them. In a geographic system, x is
 * the longitude. [srid] is 0 when the value names no system.
 */
data class Geometry(
  val type: GeometryType,
  val points: List<List<Double>> = emptyList(),
  val parts: List<Geometry> = emptyList(),
  val hasZ: Boolean = false,
  val hasM: Boolean = false,
  val srid: Int = 0,
) {
  val isEmpty: Boolean get() = points.isEmpty() && parts.all { it.isEmpty }

  /** All points of the geometry and of its parts. */
  fun allPoints(): Sequence<List<Double>> = points.asSequence() + parts.asSequence().flatMap { it.allPoints() }

  /** The WKT text, with the SRID before it when the value has one: `SRID=4326;POINT(29 41)`. */
  fun text(): String = buildString {
    if (srid != 0) append("SRID=").append(srid).append(';')
    wkt(this)
  }

  /** The WKT text without the SRID. */
  fun wkt(): String = buildString { wkt(this) }

  private fun wkt(out: StringBuilder) {
    out.append(type.name)
    val suffix = (if (hasZ) "Z" else "") + (if (hasM) "M" else "")
    if (suffix.isNotEmpty()) out.append(' ').append(suffix).append(' ')
    body(out)
  }

  private fun body(out: StringBuilder) {
    if (points.isEmpty() && parts.isEmpty()) {
      out.append(if (out.endsWith(" ") || out.endsWith("(") || out.endsWith(",")) "EMPTY" else " EMPTY")
      return
    }
    out.append('(')
    if (parts.isEmpty()) points.joinTo(out, ",") { point -> point.joinToString(" ", transform = ::number) }
    else parts.forEachIndexed { i, part ->
      if (i > 0) out.append(',')
      if (type == GeometryType.GEOMETRYCOLLECTION) part.wkt(out) else part.body(out)
    }
    out.append(')')
  }

  /** The WKB bytes in the form that PostGIS and MySQL read for two dimensions. Little endian, without the SRID. */
  fun wkb(): ByteArray = ByteArrayOutputStream().also(::wkb).toByteArray()

  private fun wkb(out: ByteArrayOutputStream) {
    fun int(value: Int) = out.write(little(4).putInt(value).array())
    fun points(list: List<List<Double>>) = list.forEach { point -> point.forEach { out.write(little(8).putDouble(it).array()) } }
    out.write(1)
    int(type.ordinal + 1 + (if (hasZ) 1000 else 0) + (if (hasM) 2000 else 0))
    when (type) {
      GeometryType.POINT -> points(points.ifEmpty { listOf(List(2 + (if (hasZ) 1 else 0) + (if (hasM) 1 else 0)) { Double.NaN }) })
      GeometryType.LINESTRING -> { int(points.size); points(points) }
      GeometryType.POLYGON -> { int(parts.size); parts.forEach { int(it.points.size); points(it.points) } }
      else -> { int(parts.size); parts.forEach { it.wkb(out) } }
    }
  }

  /** The form in which MySQL keeps a geometry: the SRID and the WKB bytes. */
  fun mysql(): ByteArray = little(4).putInt(srid).array() + wkb()

  companion object {
    private fun little(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun number(value: Double): String =
      if (value == Math.rint(value) && kotlin.math.abs(value) < 1e15) value.toLong().toString() else java.math.BigDecimal(value.toString()).stripTrailingZeros().toPlainString()

    /** The geometry of a cell: WKT with or without an SRID, the hex form of PostGIS, GeoJSON, or an object with `lat` and `lon`. Null for another text. */
    fun parse(text: String?): Geometry? {
      val value = text?.trim().orEmpty()
      if (value.length < 5) return null
      return runCatching {
        when {
          value[0] == '{' -> json(JsonParser.parseString(value).asJsonObject)
          value[0] == '0' -> if (HEX.matches(value)) fromWkb(java.util.HexFormat.of().parseHex(value)) else null
          value[0].isLetter() -> WktReader(value).read()
          else -> null
        }
      }.getOrNull()
    }

    private val HEX = Regex("0[01]([0-9A-Fa-f]{2})+")

    /** Reads WKB, and EWKB with its flags for the dimensions and the SRID. Null for a type with curves. */
    fun fromWkb(bytes: ByteArray): Geometry? = runCatching { WkbReader(ByteBuffer.wrap(bytes)).readAll() }.getOrNull()

    fun fromMysql(bytes: ByteArray): Geometry? {
      if (bytes.size < 9) return null
      val srid = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt()
      return fromWkb(bytes.copyOfRange(4, bytes.size))?.copy(srid = srid)
    }

    private fun json(json: JsonObject): Geometry? {
      val name = json.get("type")?.takeIf { it.isJsonPrimitive }?.asString
      if (name == "Feature") return json(json.getAsJsonObject("geometry"))
      if (name == "FeatureCollection") return Geometry(GeometryType.GEOMETRYCOLLECTION, parts = json.getAsJsonArray("features").mapNotNull { json(it.asJsonObject) }, srid = WGS84)
      val type = GeometryType.entries.find { it.json.equals(name, ignoreCase = true) }
      if (type == null) {
        val lat = json.get("lat")?.asDouble ?: return null
        val lon = (json.get("lon") ?: json.get("lng"))?.asDouble ?: return null
        return Geometry(GeometryType.POINT, listOf(listOf(lon, lat)), srid = WGS84)
      }
      if (type == GeometryType.GEOMETRYCOLLECTION) return Geometry(type, parts = json.getAsJsonArray("geometries").mapNotNull { json(it.asJsonObject) }, srid = WGS84)
      return coordinates(type, json.getAsJsonArray("coordinates"), WGS84)
    }

    private fun coordinates(type: GeometryType, array: JsonArray, srid: Int): Geometry {
      // More than three numbers are not in the standard.
      fun point(item: JsonArray) = item.take(3).map { it.asDouble }
      val points = when {
        type == GeometryType.POINT -> if (array.isEmpty) emptyList() else listOf(point(array))
        type == GeometryType.LINESTRING -> array.map { point(it.asJsonArray) }
        else -> return Geometry(type, parts = array.map { coordinates(type.part!!, it.asJsonArray, 0) }, srid = srid).withZ()
      }
      require(points.all { it.size >= 2 })
      return Geometry(type, points, srid = srid).withZ()
    }

    private fun Geometry.withZ() = copy(hasZ = allPoints().firstOrNull()?.size == 3)

    const val WGS84 = 4326
  }
}

private class WkbReader(private val buffer: ByteBuffer) {
  fun readAll(): Geometry? = read()?.takeIf { !buffer.hasRemaining() }

  private fun read(): Geometry? {
    buffer.order(if (buffer.get().toInt() == 1) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
    val code = buffer.getInt()
    val number = code and 0x0FFFFFFF
    val hasZ = code and Z_FLAG != 0 || number / 1000 in setOf(1, 3)
    val hasM = code and M_FLAG != 0 || number / 1000 in setOf(2, 3)
    val srid = if (code and SRID_FLAG != 0) buffer.getInt() else 0
    val type = GeometryType.entries.getOrNull(number % 1000 - 1) ?: return null
    val size = 2 + (if (hasZ) 1 else 0) + (if (hasM) 1 else 0)
    fun point() = List(size) { buffer.getDouble() }
    fun count(bytes: Int) = buffer.getInt().also { require(it >= 0 && it.toLong() * bytes <= buffer.remaining()) }
    fun line() = List(count(size * 8)) { point() }
    val empty = Geometry(type, hasZ = hasZ, hasM = hasM, srid = srid)
    return when (type) {
      // An empty point has no other form.
      GeometryType.POINT -> point().let { if (it[0].isNaN()) empty else empty.copy(points = listOf(it)) }
      GeometryType.LINESTRING -> empty.copy(points = line())
      GeometryType.POLYGON -> empty.copy(parts = List(count(4)) { Geometry(GeometryType.LINESTRING, line(), hasZ = hasZ, hasM = hasM) })
      else -> empty.copy(parts = List(count(5)) { (read() ?: return null).copy(srid = 0) })
    }
  }

  private companion object {
    const val Z_FLAG = 0x80000000.toInt()
    const val M_FLAG = 0x40000000
    const val SRID_FLAG = 0x20000000
  }
}

private class WktReader(private val text: String) {
  private var at = 0

  fun read(): Geometry? {
    val srid = SRID.matchAt(text, 0)?.let { at = it.value.length; it.groupValues[1].toInt() } ?: 0
    val geometry = tagged() ?: return null
    space()
    return geometry.copy(srid = srid).takeIf { at == text.length }
  }

  private fun space() {
    while (at < text.length && text[at].isWhitespace()) at++
  }

  private fun word(): String {
    space()
    val start = at
    while (at < text.length && text[at].isLetter()) at++
    return text.substring(start, at).uppercase()
  }

  private fun next(char: Char): Boolean {
    space()
    return (at < text.length && text[at] == char).also { if (it) at++ }
  }

  private fun tagged(): Geometry? {
    val name = word()
    // "POINTZ" and "POINT Z" are the same.
    val type = GeometryType.entries.filter { name.startsWith(it.name) }.maxByOrNull { it.name.length } ?: return null
    var suffix = name.removePrefix(type.name)
    val start = at
    if (suffix.isEmpty()) suffix = word().also { if (it == "EMPTY") at = start }.takeIf { it != "EMPTY" }.orEmpty()
    if (suffix !in setOf("", "Z", "M", "ZM")) return null
    return body(type, 'Z' in suffix, 'M' in suffix)
  }

  private fun body(type: GeometryType, z: Boolean, m: Boolean): Geometry {
    val empty = Geometry(type, hasZ = z, hasM = m)
    if (!next('(')) {
      require(word() == "EMPTY")
      return empty
    }
    if (type == GeometryType.POINT || type == GeometryType.LINESTRING) {
      val points = list { point() }
      val size = points.first().size
      require(points.all { it.size == size } && (type == GeometryType.LINESTRING || points.size == 1))
      // The old form "POINT(1 2 3)" has no letter for the third number.
      return empty.copy(points = points, hasZ = z || size == 4 || size == 3 && !m, hasM = m || size == 4)
    }
    val parts = list {
      space()
      when {
        type == GeometryType.GEOMETRYCOLLECTION -> requireNotNull(tagged())
        // "MULTIPOINT(1 2, 3 4)" is also valid.
        type == GeometryType.MULTIPOINT && text[at] != '(' && !text[at].isLetter() ->
          Geometry(GeometryType.POINT, listOf(point())).let { it.copy(hasZ = z || it.points[0].size > 2, hasM = m) }
        else -> body(type.part!!, z, m)
      }
    }
    return empty.copy(parts = parts, hasZ = z || parts.any { it.hasZ }, hasM = m || parts.any { it.hasM })
  }

  private fun <T> list(item: () -> T): List<T> = buildList {
    do add(item()) while (next(','))
    require(next(')'))
  }

  private fun point(): List<Double> = buildList {
    while (true) {
      space()
      val start = at
      while (at < text.length && (text[at].isLetterOrDigit() || text[at] in "+-.")) at++
      if (at == start) break
      add(text.substring(start, at).toDouble())
    }
    require(size in 2..4)
  }

  private companion object {
    val SRID = Regex("""SRID\s*=\s*(\d{1,6})\s*;""", RegexOption.IGNORE_CASE)
  }
}
