package dev.restudio.uitest

import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForProjectOpen
import dev.restudio.data.ui.UiTestIde
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The functions of the .NET plugin in a solution with more projects. */
class DotnetUiTest {
  @Test
  fun solution() {
    val project = UiTestIde.newProject("dotnet-solution").copySample("dotnet")
    val service = "src/Shop.Application/ProductService.cs"
    UiTestIde.run("dotnet-solution", project) {
      waitForProjectOpen(3.minutes)
      checks("dotnet") {
        check("the server reads the solution") { waitForServer(service, "p.PriceWithTax", "PriceWithTax", Place("Product.cs", 5)) }
        check("the Solution view shows the projects") {
          showProjectView("RestudioSolutionPane")
          waitFor("The solution shows", 60.seconds) { projectTree().lines().any { it == "src" } }
          for (folder in listOf("tests", "src")) projectTree().doubleClickRow { it == folder }
          waitFor("The projects show", 60.seconds, getter = { projectTree().lines() }) { lines ->
            listOf("Solution 'Shop'", "Shop.Api", "Shop.Domain", "Shop.Domain.Tests").all { name -> lines.any { name.compact() in it.compact() } }
          }
        }
        check("the types of the packages are known after the restore") {
          val editor = open("tests/Shop.Domain.Tests/ProductTests.cs")
          waitFor("The test has no problem", 90.seconds, getter = { problems(editor) }) { it.isEmpty() }
        }
        check("a class in a new folder from outside the editor is known") {
          val editor = open("src/Shop.Cli/Program.cs")
          val original = editor.text
          editor.text = "$original\nConsole.WriteLine(new Tools.Wrench().Size);\n"
          waitFor("The class is not known", 60.seconds, getter = { problems(editor) }) { found -> found.any { "Tools" in it } }
          project.writeFiles(mapOf("src/Shop.Cli/Tools/Wrench.cs" to "namespace Tools;\n\npublic class Wrench\n{\n    public int Size => 1;\n}"))
          readFilesAgain()
          waitFor("The file has no problem", 90.seconds, getter = { problems(editor) }) { found -> found.none { "Tools" in it || "Wrench" in it } }
          editor.text = original
        }
        check("build of the solution shows its result") {
          projectTree().clickRow { "Solution" in it }
          invokeAction("ReStudio.Dotnet.Build", now = false, component = projectTree().component)
          waitForText("//div[@class='EditorComponentImpl' or contains(@class, 'ConsoleView') or contains(@class, 'RunContent')]", "Build succeeded", timeout = 4.minutes)
        }
        check("rename changes the other projects") {
          val editor = open("src/Shop.Domain/Product.cs")
          editor.moveCaretToOffset(editor.offsetOf("PriceWithTax(decimal") + 2)
          rename(editor, "GrossPrice")
          // The rename changes more than one file, so the IDE shows its changes first.
          waitForText("//div[@class='InternalDecoratorImpl']", "Changes to rename to 'GrossPrice'", "Shop.Domain.Tests")
          ui.x("//div[contains(@class, 'Button') and @visible_text='Do Refactor']").clickMiddle()
          waitFor("The service has the new name", 30.seconds) { "p.GrossPrice(rate)" in open(service).text }
          waitFor("The test has the new name", 30.seconds) { "product.GrossPrice(0.2m)" in open("tests/Shop.Domain.Tests/ProductTests.cs").text }
        }
        check("a class from outside the editor is known") {
          val editor = open("src/Shop.Cli/Program.cs")
          val original = editor.text
          editor.text = "$original\nConsole.WriteLine(new Extra().Version);\n"
          waitFor("The class is not known", 60.seconds, getter = { problems(editor) }) { found -> found.any { "Extra" in it } }
          project.writeFiles(mapOf("src/Shop.Cli/Extra.cs" to "public class Extra\n{\n    public string Version => \"1\";\n}"))
          readFilesAgain()
          waitFor("The file has no problem", 90.seconds, getter = { problems(editor) }) { found -> found.none { "Extra" in it || "Version" in it } }
          editor.text = original
        }
        check("a test runs from its icon") {
          val file = "tests/Shop.Domain.Tests/ProductTests.cs"
          val line = open(file).getLineNumber("public void PriceWithTaxAddsTheRate")
          waitFor("The test has an icon", 60.seconds, getter = { runIcons() }) { line in it }
          clickRunIcon(line, "Run")
          // The tree hides the passed tests.
          waitForText("//div[@class='InternalDecoratorImpl']", "1 test passed", timeout = 3.minutes)
        }
        check("a library class opens decompiled and read-only") {
          val editor = open("src/Shop.Cli/Program.cs")
          editor.moveCaretToOffset(editor.offsetOf("Console.WriteLine", "Console") + 2)
          editor.action("GotoDeclarationOnly")
          waitForText("//div[contains(@class, 'EditorNotificationPanel')]", "decompiled from a compiled library")
        }
        check("the NuGet window shows the packages") {
          open("tests/Shop.Domain.Tests/ProductTests.cs")
          showToolWindow("NuGet")
          waitForText("//div[@class='InternalDecoratorImpl']", "Installed packages", timeout = 60.seconds)
        }
        paintWindows("dotnet-solution")
      }
    }
  }
}
