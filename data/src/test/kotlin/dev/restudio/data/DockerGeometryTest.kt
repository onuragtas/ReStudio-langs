package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.DockerSupport.cleanup
import dev.restudio.data.DockerSupport.docker
import dev.restudio.data.DockerSupport.freePort
import dev.restudio.data.DockerSupport.retry
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import dev.restudio.data.backup.BackupMethod
import dev.restudio.data.backup.BackupRequest
import dev.restudio.data.backup.Backups
import dev.restudio.data.backup.RestoreRequest
import dev.restudio.data.geo.Geometry
import dev.restudio.data.geo.MapData
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnector
import dev.restudio.data.model.DataKind

/** Reads and writes geometry columns of real databases. Only with `-Prestudio.data.docker=true`. */
class DockerGeometryTest : BasePlatformTestCase() {
  private fun rows(session: DataSession, sql: String) = session.execute(sql) as QueryResult.Table

  /** Reads the place, writes it back without a change, writes a new place and a NULL, and adds a row. [x] gives the x of the row 1 from the server. */
  private fun check(session: DataSession, query: String, srid: Int, x: String) {
    val before = rows(session, query)
    val place = before.columns.indexOf("place")
    val text = before.rows[0][place]!!
    assertEquals("SRID=$srid;POINT(29 41)", text)
    val target = before.editTarget!!
    session.applyEdits(target, listOf(RowEdit.Update(mapOf("id" to "1"), mapOf("place" to text))))
    assertEquals(before.rows, rows(session, query).rows)
    session.applyEdits(target, listOf(
      RowEdit.Update(mapOf("id" to "1"), mapOf("place" to "SRID=$srid;POINT(30.5 40)")),
      RowEdit.Update(mapOf("id" to "2"), mapOf("place" to null)),
      RowEdit.Insert(mapOf("id" to "3", "place" to "SRID=$srid;POINT(10 20)")),
    ))
    assertEquals(listOf("SRID=$srid;POINT(30.5 40)", null, "SRID=$srid;POINT(10 20)"), rows(session, query).rows.map { it[place] })
    assertEquals(30.5, rows(session, x).rows.single().single()!!.toDouble(), 1e-9)
  }

  /** A dump and a restore keep the places. [path] is the schema or the database of the table. */
  private fun checkBackup(config: ConnectionConfig, session: DataSession, path: Map<String, String>, query: String) {
    val before = rows(session, query).rows
    val file = java.nio.file.Files.createTempFile("restudio-geo", ".sql")
    try {
      val monitor = object : dev.restudio.data.backup.BackupMonitor {}
      val backup = Backups.backup(BackupRequest(config, path, listOf("shops"), file, BackupMethod.BUILT_IN), session, null, monitor)
      assertTrue(backup.log.joinToString("\n"), backup.ok)
      session.execute("DELETE FROM shops")
      val restore = Backups.restore(RestoreRequest(config, path, file, BackupMethod.BUILT_IN, clean = true), session, null, monitor)
      assertTrue(restore.log.joinToString("\n"), restore.ok)
      assertEquals(before, rows(session, query).rows)
    }
    finally {
      java.nio.file.Files.delete(file)
    }
  }

  private fun withServer(name: String, inner: Int, image: String, vararg options: String, block: (Int) -> Unit) {
    if (!DockerSupport.enabled) return
    val port = freePort()
    cleanup(listOf(name)) {
      docker("run", "-d", "--name", name, "-p", "127.0.0.1:$port:$inner", *options, image)
      block(port)
    }
  }

  fun `test PostGIS`() = withServer("restudio-geo-postgis", 5432, "imresamu/postgis:17-3.5-alpine", "-e", "POSTGRES_PASSWORD=secret") { port ->
    val config = ConnectionConfig().apply { this.port = port; user = "postgres" }
    // The server starts two times: first for the scripts of the image.
    retry { DataConnector.connect(config, "secret", null).use { rows(it, "SELECT postgis_version()") } }
    Thread.sleep(3000)
    retry { DataConnector.connect(config, "secret", null) }.use { session ->
      session.execute("CREATE EXTENSION IF NOT EXISTS postgis")
      session.execute("CREATE TABLE shops (id INT PRIMARY KEY, place geometry(Point, 4326), area geography(Polygon, 4326))")
      session.execute("INSERT INTO shops VALUES (1, 'SRID=4326;POINT(29 41)', 'POLYGON((0 0,1 0,1 1,0 0))'), (2, 'SRID=4326;POINT(1 2)', NULL)")
      assertEquals("SRID=4326;POLYGON((0 0,1 0,1 1,0 0))", rows(session, "SELECT area FROM shops ORDER BY id").rows[0][0])
      check(session, "SELECT id, place FROM shops ORDER BY id", 4326, "SELECT ST_X(place) FROM shops WHERE id = 1")
      checkBackup(config, session, mapOf(JdbcSession.SCHEMA to "public"), "SELECT id, place FROM shops ORDER BY id")
      assertEquals("LINESTRING Z (0 0 1,1 1 2)", rows(session, "SELECT 'LINESTRING Z (0 0 1,1 1 2)'::geometry").rows[0][0])
      // A curve has no simple form, so the cell keeps the text of the driver.
      assertTrue(rows(session, "SELECT 'CIRCULARSTRING(0 0,1 1,2 0)'::geometry").rows[0][0]!!.startsWith("0108"))
    }
  }

  fun `test MySQL`() = mysql("restudio-geo-mysql", "mysql:8.4", true)

  fun `test MariaDB`() = mysql("restudio-geo-mariadb", "mariadb:10.11", false)

  private fun mysql(name: String, image: String, hasSystems: Boolean) = withServer(name, 3306, image, "-e", "MYSQL_ROOT_PASSWORD=secret", "-e", "MYSQL_DATABASE=shop") { port ->
    val config = ConnectionConfig().apply { kind = DataKind.MYSQL; host = "127.0.0.1"; this.port = port; user = "root"; database = "shop" }
    retry { DataConnector.connect(config, "secret", null) }.use { session ->
      session.execute("CREATE TABLE shops (id INT PRIMARY KEY, place POINT, area GEOMETRY)")
      // MySQL 8 reads the latitude first here. The IDE always shows the longitude first.
      val first = if (hasSystems) "ST_GeomFromText('POINT(41 29)', 4326)" else "ST_GeomFromText('POINT(29 41)', 4326)"
      session.execute("INSERT INTO shops VALUES (1, $first, ST_GeomFromText('POLYGON((0 0,4 0,4 4,0 0))')), (2, $first, NULL)")
      assertEquals("POLYGON((0 0,4 0,4 4,0 0))", rows(session, "SELECT area FROM shops ORDER BY id").rows[0][0])
      check(session, "SELECT id, place FROM shops ORDER BY id", 4326, "SELECT ${if (hasSystems) "ST_Longitude" else "ST_X"}(place) FROM shops WHERE id = 1")
      checkBackup(config, session, mapOf(JdbcSession.CATALOG to "shop"), "SELECT id, place FROM shops ORDER BY id")
    }
  }

  fun `test SQL Server`() = withServer("restudio-geo-sqlserver", 1433, "mcr.microsoft.com/mssql/server:2022-latest", "--platform", "linux/amd64", "-e", "ACCEPT_EULA=Y", "-e", "MSSQL_SA_PASSWORD=Secret_Passw0rd") { port ->
    val config = ConnectionConfig().apply { kind = DataKind.SQLSERVER; host = "localhost"; this.port = port; user = "sa" }
    retry(300) { DataConnector.connect(config, "Secret_Passw0rd", null) }.use { session ->
      session.execute("CREATE TABLE shops (id INT PRIMARY KEY, place geography, area geometry, code UNIQUEIDENTIFIER)")
      session.execute("INSERT INTO shops VALUES (1, geography::Point(41, 29, 4326), 'POLYGON((0 0,4 0,4 4,0 0))', NEWID()), (2, geography::Point(1, 2, 4326), NULL, NULL)")
      val area = rows(session, "SELECT id, area FROM shops ORDER BY id")
      assertEquals(Geometry.parse("POLYGON((0 0,4 0,4 4,0 0))"), Geometry.parse(area.rows[0][1]))
      session.applyEdits(area.editTarget!!, listOf(RowEdit.Update(mapOf("id" to "1"), mapOf("area" to "POINT(5 6)"))))
      assertEquals(Geometry.parse("POINT(5 6)"), Geometry.parse(rows(session, "SELECT area FROM shops WHERE id = 1").rows[0][0]))
      check(session, "SELECT id, place FROM shops ORDER BY id", 4326, "SELECT place.Long FROM shops WHERE id = 1")
      checkBackup(config, session, mapOf(JdbcSession.SCHEMA to "dbo"), "SELECT id, place, area, code FROM shops ORDER BY id")
    }
  }

  fun `test MongoDB`() = withServer("restudio-geo-mongo", 27017, "mongo:8") { port ->
    val config = ConnectionConfig().apply { kind = DataKind.MONGODB; host = "127.0.0.1"; this.port = port; database = "shop" }
    retry { DataConnector.connect(config, null, null) }.use { session ->
      session.execute("db.shops.insertMany([{name: 'one', place: {type: 'Point', coordinates: [29, 41.5]}}, {name: 'two', place: {type: 'LineString', coordinates: [[1, 2], [3, 4]]}}])")
      val result = rows(session, "db.shops.find({})")
      val source = MapData.sources(result.columns, result.rows).single()
      assertEquals("place", source.title)
      assertEquals(listOf("SRID=4326;POINT(29 41.5)", "SRID=4326;LINESTRING(1 2,3 4)"), MapData.of(result.rows, source, null).features.map { it.geometry.text() })
    }
  }
}
