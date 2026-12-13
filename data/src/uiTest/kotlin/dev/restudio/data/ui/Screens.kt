package dev.restudio.data.ui

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.ui.components.UiComponent
import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.remote.Window
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assertions.fail
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.math.abs
import kotlin.time.Duration.Companion.seconds

@Remote("javax.swing.JComponent")
interface SwingComponent {
  fun getVisibleRect(): Rectangle
  fun paint(graphics: RemoteGraphics)
}

@Remote("java.awt.Frame")
interface SwingFrame {
  fun setExtendedState(state: Int)
}

@Remote("java.awt.Graphics2D")
interface RemoteGraphics {
  fun dispose()
}

@Remote("java.awt.image.BufferedImage")
interface RemoteImage {
  fun createGraphics(): RemoteGraphics
}

@Remote("java.io.File")
interface RemoteFile

@Remote("javax.imageio.ImageIO")
interface RemoteImageIO {
  fun write(image: RemoteImage, format: String, file: RemoteFile): Boolean
}

/** Gives the IDE window a size. The IDE can restore its own size while it starts, so this repeats until the size stays. */
fun Driver.resizeIde(width: Int, height: Int) {
  val frame = ideFrame()
  var stable = 0
  waitFor("The IDE window is $width px wide", 30.seconds, interval = 1.seconds) {
    if (frame.component.width == width && frame.component.height == height) {
      stable++
    }
    else {
      stable = 0
      withContext(OnDispatcher.EDT) {
        cast(frame.component, SwingFrame::class).setExtendedState(0)
        cast(frame.component, Window::class).setBounds(0, 40, width, height)
      }
    }
    stable >= 3
  }
}

/** The place of the component on the screen. */
val UiComponent.screenBounds: Rectangle
  get() = component.let { c -> Rectangle(c.getLocationOnScreen(), c.getBounds().size) }

/** True when no parent cuts a part of the component. */
fun UiComponent.isWhole(): Boolean = driver.withContext(OnDispatcher.EDT) {
  val visible = driver.cast(component, SwingComponent::class).getVisibleRect()
  visible.width > 0 && visible.width >= component.width && visible.height >= component.height
}

/** Checks that each of [parts] shows completely, and that no part is over another one. The key is the name for the message. */
fun checkVisible(parts: Map<String, UiComponent>) {
  fun problems(): List<String> {
    val bounds = parts.mapValues { it.value.screenBounds }
    val cut = parts.filterValues { !it.isWhole() }.keys.map { "'$it' is cut: ${bounds[it]}" }
    val names = parts.keys.toList()
    val covered = names.flatMapIndexed { i, a ->
      names.drop(i + 1).filter { b -> bounds.getValue(a).intersects(bounds.getValue(b)) }.map { b -> "'$a' and '$b' overlap: ${bounds[a]}, ${bounds[b]}" }
    }
    return cut + covered
  }
  // The layout can need a moment after a resize.
  waitFor("All parts are visible", 15.seconds, getter = ::problems, checker = { it.isEmpty() })
}

/**
 * Compares a component with a reference picture of this operating system.
 *
 * The IDE paints the component into a picture. This does not need the screen recording permission, and other windows do
 * not change the result.
 */
object ScreenReference {
  /** A pixel differs when one of its colors differs by more than this value. It allows for other anti-aliasing. */
  private const val COLOR_TOLERANCE = 24

  /** The part of the pixels that can differ. A missing toolbar button is above it. */
  private const val PIXEL_TOLERANCE = 0.0005

  /** The least width of an ignored part. The width of a label changes with its number. */
  private const val IGNORED_WIDTH = 300

  /** The width of the ignored border. */
  private const val BORDER = 5

  private val os = System.getProperty("os.name").lowercase().let { if ("mac" in it) "mac" else if ("win" in it) "windows" else "linux" }

  private val references = Path(System.getProperty("restudio.uiTest.references") ?: "src/uiTest/resources/reference").resolve(os)

  /**
   * Compares [component] with the reference [name]. The parts in [ignored] can change, for example a duration.
   * Without a reference for this operating system, the test only saves the picture as a candidate.
   */
  fun check(name: String, component: UiComponent, ignored: List<UiComponent> = emptyList()) {
    val output = UiTestIde.screenshotDir.resolve("reference-$os").createDirectories()
    val actualFile = output.resolve("$name.png")
    val diffFile = output.resolve("$name-diff.png").also { it.deleteIfExists() }
    val actual = paintStable(component, actualFile)
    val origin = component.screenBounds
    val parts = ignored.map { it.screenBounds }.map { Rectangle(it.x - origin.x, it.y - origin.y, maxOf(it.width, IGNORED_WIDTH), it.height) }
    hide(actual, parts)
    ImageIO.write(actual, "png", actualFile.toFile())

    val referenceFile = references.resolve("$name.png")
    if (!referenceFile.exists()) {
      println("ScreenReference: no reference for $os. Check $actualFile and copy it to $referenceFile.")
      return
    }
    val reference = ImageIO.read(referenceFile.toFile())
    if (reference.width != actual.width || reference.height != actual.height) {
      fail<Unit>("'$name' is ${actual.width}x${actual.height}, and the reference is ${reference.width}x${reference.height}. See $actualFile.")
    }
    hide(reference, parts)
    val (diff, count) = compare(reference, actual)
    val share = count.toDouble() / (actual.width * actual.height)
    println("ScreenReference: '$name' differs in $count pixels (${"%.4f".format(share * 100)} %)")
    if (share > PIXEL_TOLERANCE) {
      ImageIO.write(diff, "png", diffFile.toFile())
      fail<Unit>("'$name' differs from the reference in $count pixels. See $actualFile and $diffFile.")
    }
  }

  /** Paints over the [parts] and the border. The color of the project shows at the border, and it depends on the name of the project. */
  private fun hide(picture: BufferedImage, parts: List<Rectangle>) {
    val graphics = picture.createGraphics()
    graphics.color = Color.GRAY
    parts.forEach(graphics::fill)
    graphics.stroke = BasicStroke(2f * BORDER)
    graphics.drawRect(0, 0, picture.width, picture.height)
    graphics.dispose()
  }

  /** Paints the component until two pictures in a row are the same. Icons and toolbars load late. */
  private fun paintStable(component: UiComponent, file: Path): BufferedImage {
    var last = paint(component, file)
    waitFor("The picture does not change", 30.seconds, interval = 1.seconds) {
      val next = paint(component, file)
      val same = next.width == last.width && next.height == last.height && compare(last, next).second == 0
      last = next
      same
    }
    return last
  }

  /** Paints the component into a picture and saves it as [file]. */
  fun paint(component: UiComponent, file: Path): BufferedImage {
    val driver = component.driver
    driver.withContext(OnDispatcher.EDT) {
      val image = driver.new(RemoteImage::class, component.component.width, component.component.height, BufferedImage.TYPE_INT_RGB)
      val graphics = image.createGraphics()
      driver.cast(component.component, SwingComponent::class).paint(graphics)
      graphics.dispose()
      check(driver.utility(RemoteImageIO::class).write(image, "png", driver.new(RemoteFile::class, file.toString())))
    }
    return ImageIO.read(file.toFile())
  }

  /** Gives a picture with the different pixels in red, and their number. */
  private fun compare(a: BufferedImage, b: BufferedImage): Pair<BufferedImage, Int> {
    val diff = BufferedImage(a.width, a.height, BufferedImage.TYPE_INT_RGB)
    var count = 0
    for (y in 0 until a.height) for (x in 0 until a.width) {
      val p = a.getRGB(x, y)
      val q = b.getRGB(x, y)
      val differs = listOf(16, 8, 0).any { shift -> abs((p shr shift and 0xFF) - (q shr shift and 0xFF)) > COLOR_TOLERANCE }
      if (differs) count++
      diff.setRGB(x, y, if (differs) 0xFF0000 else q shr 2 and 0x3F3F3F)
    }
    return diff to count
  }
}
