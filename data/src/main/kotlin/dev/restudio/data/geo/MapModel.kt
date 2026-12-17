package dev.restudio.data.geo

import java.awt.geom.Path2D
import java.awt.geom.Point2D
import java.awt.geom.Rectangle2D
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.atan
import kotlin.math.sinh
import kotlin.math.tan

/** Where a value is: on the world map, or only on a plane because the IDE does not know its system. */
enum class MapSystem { WORLD, PLANE }

/**
 * The places of the map. On the world map, x and y go from 0 to 1 over the square Web Mercator world, with y down. On a
 * plane, they are the numbers of the value, with y up.
 */
object Projection {
  private const val MAX_LATITUDE = 85.05112878
  private const val EARTH = 20037508.342789244
  /** WGS 84, NAD 83 and ETRS 89. On a world map, they are the same. */
  private val DEGREES = setOf(4326, 4269, 4258)
  private val METERS = setOf(3857, 900913, 3785, 102100)

  /** The system for [geometries]. Without an SRID, numbers that fit a longitude and a latitude are degrees. */
  fun system(geometries: List<Geometry>): MapSystem =
    if (geometries.all { it.srid in DEGREES || it.srid in METERS || it.srid == 0 && isDegrees(it) }) MapSystem.WORLD else MapSystem.PLANE

  private fun isDegrees(geometry: Geometry) = geometry.allPoints().all { abs(it[0]) <= 180 && abs(it[1]) <= 90 }

  fun place(point: List<Double>, srid: Int, system: MapSystem): Point2D.Double = when {
    system == MapSystem.PLANE -> Point2D.Double(point[0], -point[1])
    srid in METERS -> Point2D.Double(0.5 + point[0] / (2 * EARTH), 0.5 - point[1] / (2 * EARTH))
    else -> degrees(point[0], point[1])
  }

  fun degrees(longitude: Double, latitude: Double): Point2D.Double {
    val radians = Math.toRadians(latitude.coerceIn(-MAX_LATITUDE, MAX_LATITUDE))
    return Point2D.Double(longitude / 360 + 0.5, 0.5 - asinh(tan(radians)) / (2 * PI))
  }

  /** The longitude and the latitude of a place on the world map. */
  fun toDegrees(place: Point2D): Point2D.Double =
    Point2D.Double((place.x - 0.5) * 360, Math.toDegrees(atan(sinh((0.5 - place.y) * 2 * PI))))
}

/** One row on the map. [points] are its single points, [lines] its lines, and [areas] its polygons. A polygon can have holes. */
class Feature(val row: Int, val label: String, val geometry: Geometry, system: MapSystem) {
  val points: List<Point2D.Double>
  val lines = Path2D.Double()
  val areas = Path2D.Double(Path2D.WIND_EVEN_ODD)
  val bounds: Rectangle2D

  init {
    val points = mutableListOf<Point2D.Double>()
    fun add(path: Path2D, line: Geometry, close: Boolean) {
      line.points.map { Projection.place(it, geometry.srid, system) }.forEachIndexed { i, p -> if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y) }
      if (close && line.points.isNotEmpty()) path.closePath()
    }
    fun walk(part: Geometry) {
      when (part.type) {
        GeometryType.POINT -> part.points.mapTo(points) { Projection.place(it, geometry.srid, system) }
        GeometryType.LINESTRING -> add(lines, part, false)
        GeometryType.POLYGON -> part.parts.forEach { add(areas, it, true) }
        else -> part.parts.forEach(::walk)
      }
    }
    walk(geometry)
    this.points = points
    val places = geometry.allPoints().map { Projection.place(it, geometry.srid, system) }.toList()
    val x = places.minOf { it.x }
    val y = places.minOf { it.y }
    bounds = Rectangle2D.Double(x, y, places.maxOf { it.x } - x, places.maxOf { it.y } - y)
  }
}

/** The features of a result. [skipped] is the number of the rows whose value is no geometry that the IDE can read. */
class MapData(val features: List<Feature>, val system: MapSystem, val skipped: Int) {
  val bounds: Rectangle2D? = features.map { it.bounds }.reduceOrNull { a, b -> a.createUnion(b) }

  companion object {
    private val LATITUDE = Regex("(?:.*_)?(?:lat|latitude|enlem)", RegexOption.IGNORE_CASE)
    private val LONGITUDE = Regex("(?:.*_)?(?:lon|lng|long|longitude|boylam)", RegexOption.IGNORE_CASE)

    /** The number of rows that decide whether a column has geometries. */
    private const val SAMPLE = 50

    /** The source of the places: one column, or the two columns of a latitude and a longitude. */
    data class Source(val title: String, val column: Int, val longitude: Int? = null)

    fun sources(columns: List<String>, rows: List<List<String?>>): List<Source> {
      val geometries = columns.indices.filter { c -> rows.asSequence().mapNotNull { it.getOrNull(c) }.take(SAMPLE).any { Geometry.parse(it) != null } }
      val pairs = columns.indices.filter { LATITUDE.matches(columns[it]) }.mapNotNull { lat ->
        val prefix = columns[lat].substringBeforeLast('_', "")
        val lon = columns.indices.filter { LONGITUDE.matches(columns[it]) && columns[it].substringBeforeLast('_', "").equals(prefix, ignoreCase = true) }.singleOrNull() ?: return@mapNotNull null
        Source("${columns[lat]}, ${columns[lon]}", lat, lon).takeIf { source -> rows.any { geometry(it, source) != null } }
      }
      return geometries.map { Source(columns[it], it) } + pairs
    }

    private fun geometry(row: List<String?>, source: Source): Geometry? {
      if (source.longitude == null) return Geometry.parse(row.getOrNull(source.column))
      val lat = row.getOrNull(source.column)?.trim()?.toDoubleOrNull()?.takeIf { abs(it) <= 90 } ?: return null
      val lon = row.getOrNull(source.longitude)?.trim()?.toDoubleOrNull()?.takeIf { abs(it) <= 180 } ?: return null
      return Geometry(GeometryType.POINT, listOf(listOf(lon, lat)), srid = Geometry.WGS84)
    }

    /** A row with a NULL or with an empty geometry has no place, so it is not a skipped row. */
    fun of(rows: List<List<String?>>, source: Source, label: Int?): MapData {
      val values = rows.mapIndexed { i, row -> i to geometry(row, source) }
      val good = values.mapNotNull { (i, value) -> value?.takeIf { !it.isEmpty }?.let { i to it } }
      val system = Projection.system(good.map { it.second })
      val features = good.map { (i, value) -> Feature(i, label?.let { rows[i].getOrNull(it) } ?: "${i + 1}", value, system) }
      return MapData(features, system, values.count { (i, value) -> value == null && rows[i].getOrNull(source.column) != null })
    }
  }
}
