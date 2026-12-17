package dev.restudio.data.geo

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Image
import java.awt.Point
import java.awt.RenderingHints
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.AffineTransform
import java.awt.geom.Path2D
import java.awt.geom.Point2D
import java.awt.geom.Rectangle2D
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.concurrent.Executors
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.imageio.ImageIO
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow

/**
 * The shown rows on a map. The map has the borders of the countries inside the plugin, so it needs no network. The
 * street map comes from OpenStreetMap, and only after the user selects it, because the server then sees the area.
 */
class MapDialog(project: Project, private val columns: List<String>, private val rows: List<List<String?>>, column: Int? = null) : DialogWrapper(project) {
  private val sources = MapData.sources(columns, rows)
  private val sourceBox = ComboBox(sources.toTypedArray()).apply { renderer = textListCellRenderer("") { it: MapData.Companion.Source -> it.title } }
  private val labelBox = ComboBox(columns.toTypedArray())
  private val streets = JBCheckBox(DataBundle.message("map.streets"), PropertiesComponent.getInstance().getBoolean(STREETS)).apply { toolTipText = DataBundle.message("map.streets.tip") }
  private val status = JBLabel()
  val map = MapPanel { feature -> showStatus(feature) }

  init {
    title = DataBundle.message("map.title")
    isModal = false
    sources.find { it.column == column }?.let { sourceBox.selectedItem = it }
    val used = sources.flatMap { listOfNotNull(it.column, it.longitude) }
    // A column with a name says more than the first column, which is often a number.
    labelBox.selectedIndex = columns.indices.filter { it !in used }.let { free -> free.find { NAME.containsMatchIn(columns[it]) } ?: free.firstOrNull() } ?: 0
    sourceBox.addActionListener { load(true) }
    labelBox.addActionListener { load(false) }
    streets.addActionListener {
      PropertiesComponent.getInstance().setValue(STREETS, streets.isSelected)
      map.tiles = streets.isSelected
    }
    map.tiles = streets.isSelected
    init()
    load(true)
  }

  override fun createCenterPanel(): JComponent = JPanel(BorderLayout()).apply {
    add(JPanel(FlowLayout(FlowLayout.LEFT)).apply {
      add(JBLabel(DataBundle.message("map.column")).apply { labelFor = sourceBox })
      add(sourceBox)
      add(JBLabel(DataBundle.message("grid.chart.label")).apply { labelFor = labelBox })
      add(labelBox)
      add(JButton(DataBundle.message("map.fit")).apply { addActionListener { map.fit() } })
      add(streets)
    }, BorderLayout.NORTH)
    add(map.apply { preferredSize = JBUI.size(860, 520) }, BorderLayout.CENTER)
    add(status.apply { border = JBUI.Borders.emptyTop(6) }, BorderLayout.SOUTH)
  }

  override fun createActions() = arrayOf(okAction)
  override fun getDimensionServiceKey() = "ReStudio.Data.Map"
  override fun getPreferredFocusedComponent() = map

  private fun load(fit: Boolean) {
    val source = sourceBox.selectedItem as MapData.Companion.Source? ?: return
    val data = MapData.of(rows, source, labelBox.selectedIndex)
    map.show(data, fit)
    streets.isEnabled = data.system == MapSystem.WORLD
    showStatus(null)
  }

  private fun showStatus(feature: Feature?) {
    val data = map.data ?: return
    status.text = if (feature != null) {
      val text = feature.geometry.text()
      DataBundle.message("map.selected", feature.row + 1, feature.label, if (text.length > MAX_TEXT) text.take(MAX_TEXT) + "…" else text)
    }
    else listOfNotNull(
      DataBundle.message("map.count", data.features.size),
      DataBundle.message("map.skipped", data.skipped).takeIf { data.skipped > 0 },
      DataBundle.message("map.plane", data.features.map { it.geometry.srid }.distinct().sorted().joinToString()).takeIf { data.system == MapSystem.PLANE },
    ).joinToString(" ")
  }

  private companion object {
    const val STREETS = "restudio.data.map.streets"
    const val MAX_TEXT = 120
    val NAME = Regex("name|title|label|ad[ıi]?$", RegexOption.IGNORE_CASE)
  }
}

/** Draws [data]. The user moves the map with the mouse, and the wheel or the keys + and - change the scale. */
class MapPanel(private val onSelect: (Feature?) -> Unit) : JComponent() {
  var data: MapData? = null
    private set
  var selected: Feature? = null
    private set
  var tiles: Boolean = false
    set(value) {
      field = value
      repaint()
    }

  /** The pixels of one unit, and the place in the middle of the panel. */
  private var scale = 1.0
  private var center = Point2D.Double(0.5, 0.5)
  /** True until the user moves the map, so a new size of the panel still shows all. */
  private var fitted = true
  private val images = MapTiles(::repaint)

  init {
    isFocusable = true
    cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    val mouse = object : MouseAdapter() {
      private var last: Point? = null
      private var moved = false

      override fun mousePressed(e: MouseEvent) {
        requestFocusInWindow()
        last = e.point
        moved = false
      }

      override fun mouseDragged(e: MouseEvent) {
        val from = last ?: return
        if (!moved && from.distance(e.point) < JBUI.scale(3)) return
        moved = true
        center = Point2D.Double(center.x - (e.x - from.x) / scale, center.y - (e.y - from.y) / scale)
        last = e.point
        fitted = false
        repaint()
      }

      override fun mouseReleased(e: MouseEvent) {
        if (moved || !SwingUtilities.isLeftMouseButton(e)) return
        selected = find(e.point)
        onSelect(selected)
        repaint()
      }

      override fun mouseWheelMoved(e: MouseWheelEvent) = zoom(1.2.pow(-e.preciseWheelRotation), e.point)
    }
    addMouseListener(mouse)
    addMouseMotionListener(mouse)
    addMouseWheelListener(mouse)
    addComponentListener(object : ComponentAdapter() {
      override fun componentResized(e: ComponentEvent) {
        if (fitted) fit()
      }
    })
    for ((key, factor) in listOf(KeyEvent.VK_PLUS to 1.5, KeyEvent.VK_EQUALS to 1.5, KeyEvent.VK_ADD to 1.5, KeyEvent.VK_MINUS to 1 / 1.5, KeyEvent.VK_SUBTRACT to 1 / 1.5)) {
      registerKeyboardAction({ zoom(factor, Point(width / 2, height / 2)) }, KeyStroke.getKeyStroke(key, 0), WHEN_FOCUSED)
    }
  }

  override fun getAccessibleContext(): AccessibleContext {
    if (accessibleContext == null) {
      accessibleContext = object : AccessibleJComponent() {
        override fun getAccessibleRole(): AccessibleRole = AccessibleRole.CANVAS
      }.apply { accessibleName = DataBundle.message("map.title") }
    }
    return accessibleContext
  }

  fun show(data: MapData, fit: Boolean) {
    this.data = data
    selected = data.features.find { it.row == selected?.row }
    if (fit) fit() else repaint()
  }

  /** Shows all features with a small border around them. */
  fun fit() {
    val data = data ?: return
    val bounds = data.bounds ?: Rectangle2D.Double(0.0, 0.1, 1.0, 0.75)
    center = Point2D.Double(bounds.centerX, bounds.centerY)
    val room = 1 - 2 * BORDER
    val wide = if (bounds.width > 0) width * room / bounds.width else Double.MAX_VALUE
    val high = if (bounds.height > 0) height * room / bounds.height else Double.MAX_VALUE
    // One point has no size. On the world map, the first view of it shows a town.
    val most = if (data.system == MapSystem.WORLD) TILE * 2.0.pow(14) else if (minOf(wide, high) == Double.MAX_VALUE) 1.0 else Double.MAX_VALUE
    scale = minOf(wide, high, most).coerceAtLeast(Double.MIN_VALUE)
    fitted = true
    repaint()
  }

  private fun zoom(factor: Double, at: Point) {
    val before = place(at)
    scale = if (data?.system == MapSystem.PLANE) scale * factor else (scale * factor).coerceIn(TILE.toDouble() / 2, TILE * 2.0.pow(22))
    // The place under the mouse stays.
    center = Point2D.Double(before.x - (at.x - width / 2.0) / scale, before.y - (at.y - height / 2.0) / scale)
    fitted = false
    repaint()
  }

  private fun place(point: Point) = Point2D.Double(center.x + (point.x - width / 2.0) / scale, center.y + (point.y - height / 2.0) / scale)

  /** The view of the places in pixels. */
  private fun view() = AffineTransform(scale, 0.0, 0.0, scale, width / 2.0 - center.x * scale, height / 2.0 - center.y * scale)

  /** The pixel of the first place of [feature]. */
  fun pixel(feature: Feature): Point {
    val place = feature.points.firstOrNull() ?: Point2D.Double(feature.bounds.centerX, feature.bounds.centerY)
    return view().transform(place, null).let { Point(it.x.toInt(), it.y.toInt()) }
  }

  /** The feature at [point]. A point comes before a line, and a line before an area, because it is smaller. */
  fun find(point: Point): Feature? {
    val features = data?.features?.asReversed() ?: return null
    val place = place(point)
    val near = JBUI.scale(8) / scale
    val box = Rectangle2D.Double(place.x - near / 2, place.y - near / 2, near, near)
    return features.find { f -> f.points.any { hypot(it.x - place.x, it.y - place.y) <= near } }
           ?: features.find { f -> f.bounds.let { box.intersects(it.x - near, it.y - near, it.width + 2 * near, it.height + 2 * near) } && touches(f.lines, box) }
           ?: features.filter { it.areas.contains(place) }.minByOrNull { it.bounds.width * it.bounds.height }
  }

  /** True when a segment of [lines] goes through [box]. `intersects` of a path closes it first, so it is not right for a line. */
  private fun touches(lines: Path2D, box: Rectangle2D): Boolean {
    val iterator = lines.getPathIterator(null)
    val point = DoubleArray(6)
    var x = 0.0
    var y = 0.0
    while (!iterator.isDone) {
      val isMove = iterator.currentSegment(point) == java.awt.geom.PathIterator.SEG_MOVETO
      if (!isMove && box.intersectsLine(x, y, point[0], point[1])) return true
      x = point[0]
      y = point[1]
      iterator.next()
    }
    return false
  }

  override fun paintComponent(g: Graphics) {
    val g2 = g.create() as Graphics2D
    try {
      g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
      g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
      val data = data
      val world = data?.system != MapSystem.PLANE
      g2.color = if (world) SEA else UIUtil.getPanelBackground()
      g2.fillRect(0, 0, width, height)
      val view = view()
      if (world) {
        val land = view.createTransformedShape(World.borders)
        g2.color = LAND
        g2.fill(land)
        g2.color = BORDERS
        g2.stroke = BasicStroke(JBUI.scale(1).toFloat())
        g2.draw(land)
        if (tiles) paintTiles(g2)
      }
      data?.features?.forEach { if (it !== selected) paint(g2, view, it, FEATURE) }
      selected?.let { paint(g2, view, it, SELECTED) }
      if (data != null) labels(g2, view, data)
    }
    finally {
      g2.dispose()
    }
  }

  private fun paint(g: Graphics2D, view: AffineTransform, feature: Feature, color: Color) {
    g.stroke = BasicStroke(JBUI.scale(2).toFloat(), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
    val area = view.createTransformedShape(feature.areas)
    g.color = Color(color.red, color.green, color.blue, 70)
    g.fill(area)
    g.color = color
    g.draw(area)
    g.draw(view.createTransformedShape(feature.lines))
    val size = JBUI.scale(10)
    for (point in feature.points) {
      val p = view.transform(point, null)
      if (p.x < -size || p.y < -size || p.x > width + size || p.y > height + size) continue
      g.color = color
      g.fillOval(p.x.toInt() - size / 2, p.y.toInt() - size / 2, size, size)
      g.color = Color.WHITE
      g.stroke = BasicStroke(JBUI.scale(1).toFloat())
      g.drawOval(p.x.toInt() - size / 2, p.y.toInt() - size / 2, size, size)
    }
  }

  /** A label shows only when no other label is at its place. The label of the selected feature is the first. */
  private fun labels(g: Graphics2D, view: AffineTransform, data: MapData) {
    val used = mutableListOf<Rectangle2D>()
    val metrics = g.fontMetrics
    for (feature in (listOfNotNull(selected) + data.features).take(MAX_LABELS)) {
      val place = feature.points.firstOrNull() ?: Point2D.Double(feature.bounds.centerX, feature.bounds.centerY)
      val p = view.transform(place, null)
      if (p.x < 0 || p.y < 0 || p.x > width || p.y > height) continue
      val text = feature.label.take(30)
      val box = Rectangle2D.Double(p.x + JBUI.scale(8), p.y - metrics.height / 2.0, metrics.stringWidth(text) + JBUI.scale(6).toDouble(), metrics.height.toDouble())
      if (used.any { it.intersects(box) }) continue
      used += box
      g.color = LABEL
      g.fill(box)
      g.color = UIUtil.getLabelForeground()
      g.drawString(text, (box.x + JBUI.scale(3)).toFloat(), (box.y + metrics.ascent).toFloat())
    }
  }

  private fun paintTiles(g: Graphics2D) {
    val zoom = floor(ln(scale / TILE) / ln(2.0) + 0.5).toInt().coerceIn(0, 19)
    val count = 1 shl zoom
    val from = place(Point(0, 0))
    val to = place(Point(width, height))
    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
    for (x in floor(from.x * count).toInt().coerceAtLeast(0)..floor(to.x * count).toInt().coerceAtMost(count - 1)) {
      for (y in floor(from.y * count).toInt().coerceAtLeast(0)..floor(to.y * count).toInt().coerceAtMost(count - 1)) {
        val image = images.get(zoom, x, y) ?: continue
        val left = Math.round((x.toDouble() / count - center.x) * scale + width / 2.0).toInt()
        val top = Math.round((y.toDouble() / count - center.y) * scale + height / 2.0).toInt()
        val right = Math.round(((x + 1.0) / count - center.x) * scale + width / 2.0).toInt()
        val bottom = Math.round(((y + 1.0) / count - center.y) * scale + height / 2.0).toInt()
        g.drawImage(image, left, top, right - left, bottom - top, null)
      }
    }
    val text = DataBundle.message("map.osm")
    val box = JBUI.size(g.fontMetrics.stringWidth(text) / JBUI.scale(1) + 8, 18)
    g.color = LABEL
    g.fillRect(width - box.width, height - box.height, box.width, box.height)
    g.color = UIUtil.getLabelForeground()
    g.drawString(text, width - box.width + JBUI.scale(4), height - JBUI.scale(5))
  }

  private companion object {
    const val TILE = 256
    const val BORDER = 0.08
    const val MAX_LABELS = 2000
    val SEA = JBColor(0xDCE9F2, 0x1E2A33)
    val LAND = JBColor(0xF7F5EF, 0x3A3F41)
    val BORDERS = JBColor(0xB8B4A8, 0x5A6063)
    val FEATURE = JBColor(0x2F6FDE, 0x589DF6)
    val SELECTED = JBColor(0xD9480F, 0xFF922B)
    val LABEL = JBColor(Color(255, 255, 255, 210), Color(43, 45, 48, 210))
  }
}

/** The borders of the countries at 1:110 million from Natural Earth, which is in the public domain. Each line of the file is one ring. */
private object World {
  val borders: Path2D by lazy {
    val path = Path2D.Double()
    World::class.java.getResourceAsStream("/geo/world.txt")!!.bufferedReader().forEachLine { line ->
      line.split(' ').forEachIndexed { i, point ->
        val place = Projection.degrees(point.substringBefore(',').toDouble(), point.substringAfter(',').toDouble())
        if (i == 0) path.moveTo(place.x, place.y) else path.lineTo(place.x, place.y)
      }
      path.closePath()
    }
    path
  }
}

/**
 * The images of the street map. The usage policy of OpenStreetMap asks for a client name, for at most two connections,
 * and for a cache of seven days.
 */
private class MapTiles(private val onLoad: () -> Unit) {
  private data class Key(val zoom: Int, val x: Int, val y: Int)

  private val images = object : LinkedHashMap<Key, Image?>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: Map.Entry<Key, Image?>) = size > 400
  }

  /** The image, or null while it loads. The call is on the EDT. */
  fun get(zoom: Int, x: Int, y: Int): Image? {
    val key = Key(zoom, x, y)
    if (key in images) return images[key]
    images[key] = null
    EXECUTOR.execute {
      val image = runCatching { read(key) }.getOrNull()
      SwingUtilities.invokeLater {
        images[key] = image
        if (image != null) onLoad()
      }
    }
    return null
  }

  private fun read(key: Key): Image? {
    val file = FOLDER.resolve("${key.zoom}-${key.x}-${key.y}.png")
    val isFresh = Files.exists(file) && Files.getLastModifiedTime(file).toMillis() > System.currentTimeMillis() - MAX_AGE
    if (!isFresh) runCatching { download(key, file) }
    // An old image is better than no image.
    return if (Files.exists(file)) ImageIO.read(file.toFile()) else null
  }

  private fun download(key: Key, file: Path) {
    val request = HttpRequest.newBuilder(URI("https://tile.openstreetmap.org/${key.zoom}/${key.x}/${key.y}.png"))
      .header("User-Agent", "ReStudio (+https://github.com/onuragtas/ReStudio)").timeout(Duration.ofSeconds(20)).build()
    val response = CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray())
    if (response.statusCode() != 200) return
    Files.createDirectories(FOLDER)
    val part = Files.createTempFile(FOLDER, "tile", ".part")
    Files.write(part, response.body())
    Files.move(part, file, StandardCopyOption.REPLACE_EXISTING)
  }

  private companion object {
    val MAX_AGE = Duration.ofDays(7).toMillis()
    val FOLDER: Path = Path.of(PathManager.getSystemPath(), "restudio-map")
    val EXECUTOR = Executors.newFixedThreadPool(2) { Thread(it, "ReStudio map").apply { isDaemon = true } }
    val CLIENT: HttpClient by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build() }
  }
}
