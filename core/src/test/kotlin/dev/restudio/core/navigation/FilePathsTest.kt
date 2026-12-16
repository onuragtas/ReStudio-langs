package dev.restudio.core.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FilePathsTest {
  /** The `|` in [source] is the place of the click. */
  private fun at(source: String): PathInText? = FilePaths.at(source.replace("|", ""), source.indexOf('|'))

  private fun candidates(source: String) = at(source)?.candidates

  @Test
  fun `finds a path in quotes`() {
    assertEquals(listOf("./data/cities.json"), candidates("fs.readFileSync('./data/ci|ties.json', 'utf8')"))
    assertEquals(listOf("config.yaml"), candidates("""os.ReadFile("con|fig.yaml")"""))
    assertEquals(listOf("/css/app.css"), candidates("""<link href="/css/a|pp.css?v=3">"""))
  }

  @Test
  fun `gives the range without the quotes`() {
    val source = "a\nopen('x/y.txt')"
    val path = FilePaths.at(source, source.indexOf("y.txt"))!!
    assertEquals("x/y.txt", source.substring(path.start, path.end))
  }

  @Test
  fun `reads the separators of Windows`() {
    assertEquals(listOf("../Shop/Shop.csproj"), candidates("""<ProjectReference Include="..\Shop\Sh|op.csproj" />"""))
    assertEquals(listOf("Data/cities.json"), candidates("""File.ReadAllText("Data\\cit|ies.json")"""))
  }

  @Test
  fun `joins the arguments before the path`() {
    assertEquals(listOf("testdata/in/a.json", "a.json"), candidates("""filepath.Join("testdata", "in", "a|.json")"""))
    assertEquals(listOf("views/home", ), candidates("""path.join(__dirname, 'views', 'ho|me')"""))
  }

  @Test
  fun `drops a directory that the source does not show`() {
    assertEquals(listOf("/config/app.json"), candidates("`\${root}/config/a|pp.json`"))
    assertNull(at("`\${root}a|pp.json`"))
  }

  @Test
  fun `finds the files of go embed`() {
    assertEquals(listOf("templates/index.html"), candidates("//go:embed static templates/in|dex.html"))
  }

  @Test
  fun `ignores the texts that are not a path`() {
    assertNull(at("""print("hel|lo")"""))
    assertNull(at("""get("https://example.com/a|.json")"""))
    assertNull(at("""glob("data/*|.json")"""))
    assertNull(at("""a.b|.c"""))
    assertNull(at("// it's a fi|le.txt"))
    assertNull(at("""x = ""|"""))
  }

  @Test
  fun `accepts the ends of the text`() {
    assertNull(FilePaths.at("", 0))
    assertNull(FilePaths.at("abc", 3))
    assertNull(FilePaths.at("\n", 0))
  }
}
