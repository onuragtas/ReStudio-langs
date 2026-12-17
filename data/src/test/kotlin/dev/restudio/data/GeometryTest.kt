package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.geo.Geometry
import dev.restudio.data.geo.GeometryType
import dev.restudio.data.geo.MapData
import dev.restudio.data.geo.MapPanel
import dev.restudio.data.geo.MapSystem
import dev.restudio.data.geo.Projection
import java.awt.Point
import java.awt.image.BufferedImage

class GeometryTest : BasePlatformTestCase() {
  private fun text(value: String) = Geometry.parse(value)?.text()

  fun `test WKT`() {
    for (value in listOf("POINT(29.01 41)", "SRID=4326;POINT(29 41)", "POINT EMPTY", "POINT Z (1 2 3)", "POINT ZM (1 2 3 4)", "POINT M (1 2 3)", "LINESTRING(0 0,1 1.5)",
                         "POLYGON((0 0,4 0,4 4,0 0),(1 1,2 1,2 2,1 1))", "MULTIPOINT((1 2),(3 4))", "MULTILINESTRING((0 0,1 1),(2 2,3 3))",
                         "MULTIPOLYGON(((0 0,1 0,1 1,0 0)),((5 5,6 5,6 6,5 5)))", "GEOMETRYCOLLECTION(POINT(1 2),LINESTRING(0 0,1 1))", "GEOMETRYCOLLECTION(POINT EMPTY)", "POINT(0.0000001 -5)")) {
      assertEquals(value, text(value))
      val geometry = Geometry.parse(value)!!
      // The binary form keeps all, and the form of MySQL also keeps the SRID.
      assertEquals(geometry, Geometry.fromMysql(geometry.mysql()))
    }
    assertEquals("POINT(1 2)", text(" point ( 1   2 ) "))
    assertEquals("POINT Z (1 2 3)", text("POINT(1 2 3)"))
    assertEquals("POINT Z (1 2 3)", text("POINTZ(1 2 3)"))
    assertEquals("MULTIPOINT((1 2),(3 4))", text("MULTIPOINT(1 2, 3 4)"))
    for (value in listOf("POINT", "POINT(1)", "POINT(1 2", "POINT(1 2) x", "Pointless text", "CIRCULARSTRING(0 0,1 1,2 0)", "POLYGON((0 0,a b))", "0123", "hello world", "{}", "{\"a\":1}", "01FF", "12345")) {
      assertNull(value, Geometry.parse(value))
    }
  }

  fun `test the hex form of PostGIS and GeoJSON`() {
    assertEquals("SRID=4326;POINT(29 41)", text("0101000020E61000000000000000003D400000000000804440"))
    // A count that is larger than the bytes must not take the memory.
    assertNull(text("0102000000FFFFFF7F"))
    assertEquals("SRID=4326;POINT(29 41)", text("""{"type":"Point","coordinates":[29,41]}"""))
    assertEquals("SRID=4326;POLYGON((0 0,1 0,1 1,0 0))", text("""{"type":"Polygon","coordinates":[[[0,0],[1,0],[1,1],[0,0]]]}"""))
    assertEquals("SRID=4326;POINT(29 41)", text("""{"lat":41,"lon":29}"""))
    assertEquals(2, Geometry.parse("""{"type":"FeatureCollection","features":[{"type":"Feature","geometry":{"type":"Point","coordinates":[1,2]}},
      {"type":"Feature","geometry":{"type":"MultiPoint","coordinates":[[1,2],[3,4]]}}]}""")!!.parts.size)
  }

  fun `test the places on the world map`() {
    val place = Projection.place(listOf(29.0, 41.0), 4326, MapSystem.WORLD)
    val meters = Projection.place(listOf(3228265.23, 5012341.66), 3857, MapSystem.WORLD)
    assertEquals(place.x, meters.x, 1e-6)
    assertEquals(place.y, meters.y, 1e-6)
    assertEquals(41.0, Projection.toDegrees(place).y, 1e-9)
    fun system(vararg text: String) = Projection.system(text.map { Geometry.parse(it)!! })
    assertEquals(MapSystem.WORLD, system("POINT(29 41)", "SRID=3857;POINT(3228265 5012341)"))
    assertEquals(MapSystem.PLANE, system("POINT(500 41)"))
    assertEquals(MapSystem.PLANE, system("SRID=5254;POINT(29 41)"))
  }

  fun `test the sources and the rows of a result`() {
    val columns = listOf("id", "name", "home_lat", "home_lon", "area")
    val rows = listOf(
      listOf("1", "Ankara", "39.9", "32.8", "POLYGON((30 38,34 38,34 41,30 38))"),
      listOf("2", "No place", null, null, null),
      listOf("3", "Bad", "200", "32.8", "broken"),
    )
    val sources = MapData.sources(columns, rows)
    assertEquals(listOf("area", "home_lat, home_lon"), sources.map { it.title })
    val areas = MapData.of(rows, sources[0], 1)
    assertEquals(listOf("Ankara"), areas.features.map { it.label })
    assertEquals(1, areas.skipped)
    val homes = MapData.of(rows, sources[1], 1)
    assertEquals(listOf(GeometryType.POINT), homes.features.map { it.geometry.type })
    assertEquals(1, homes.skipped)
    assertEmpty(MapData.sources(listOf("a", "lat"), listOf(listOf("x", "1"))))
  }

  fun `test the map finds the feature under the mouse`() {
    val rows = listOf(listOf("SRID=4326;POINT(29 41)"), listOf("SRID=4326;POLYGON((20 35,40 35,40 45,20 45,20 35),(30 37,32 37,32 39,30 39,30 37))"), listOf("LINESTRING(0 30,10 50)"))
    val map = MapPanel { }
    map.setSize(800, 600)
    map.show(MapData.of(rows, MapData.sources(listOf("g"), rows).single(), null), true)
    map.paint(BufferedImage(800, 600, BufferedImage.TYPE_INT_RGB).createGraphics())
    fun at(longitude: Double, latitude: Double): Int? {
      val place = Projection.degrees(longitude, latitude)
      val one = map.pixel(map.data!!.features[0])
      val scale = map.pixel(map.data!!.features[1]).let { (it.x - one.x) / (Projection.degrees(30.0, 0.0).x - Projection.degrees(29.0, 0.0).x) }
      val from = Projection.degrees(29.0, 41.0)
      return map.find(Point(one.x + ((place.x - from.x) * scale).toInt(), one.y + ((place.y - from.y) * scale).toInt()))?.row
    }
    assertEquals(0, at(29.0, 41.0))
    assertEquals(1, at(38.0, 43.0))
    // The hole of the polygon, and the sea.
    assertNull(at(31.0, 38.0))
    assertNull(at(8.0, 35.0))
  }

  fun `test one point and an empty result`() {
    val rows = listOf(listOf<String?>("POINT(29 41)"))
    val map = MapPanel { }
    map.setSize(400, 300)
    val source = MapData.sources(listOf("g"), rows).single()
    map.show(MapData.of(rows, source, null), true)
    assertEquals(Point(200, 150), map.pixel(map.data!!.features.single()))
    map.show(MapData.of(listOf(listOf(null)), source, null), true)
    map.paint(BufferedImage(400, 300, BufferedImage.TYPE_INT_RGB).createGraphics())
    assertEquals(0, map.data!!.skipped)
  }
}
