package dev.restudio.uitest

import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForProjectOpen
import dev.restudio.data.ui.UiTestIde
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The functions of the Spring plugin in a Gradle project. The IDE downloads Gradle and the libraries. */
class SpringUiTest {
  @Test
  fun petclinic() {
    val project = UiTestIde.newProject("spring").copySample("spring")
    val cases = "src/main/java/org/restudio/cases/AutowiringCases.java"
    UiTestIde.run("spring", project) {
      waitForProjectOpen(3.minutes)
      checks("spring") {
        check("the wrong injections are problems") {
          val editor = open(cases)
          val expected = listOf(
            "No beans of 'NotABean' type found", "more than one bean of 'Notifier' type",
            "Cannot find bean with qualifier 'pager'", "No beans of 'RestTemplate' type found",
          )
          waitFor("The problems show", 5.minutes, interval = 3.seconds, getter = { problems(editor).filter { it.startsWith("ERROR") } }) { found ->
            found.size == expected.size && expected.all { text -> found.any { text in it } }
          }
        }
        fun openUnfolded(path: String) = open(path).also {
          // The gutter counts the lines that show, so a folded import moves the icons.
          it.action("ExpandAllRegions")
          waitFor("The code is not folded", 10.seconds) { it.foldRegions.all { region -> region.isExpanded() } }
        }
        check("the icon of an injection goes to its candidates") {
          val editor = openUnfolded(cases)
          val line = editor.getLineNumber("private Notifier ambiguous")
          waitFor("The injection has an icon", 60.seconds, getter = { gutterIcons("springinjection") }) { line in it }
          clickGutterIcon(line, "springinjection")
          waitFor("The popup has the beans", 20.seconds, getter = { popupText() }) { "MailNotifier" in it && "SmsNotifier" in it }
          editor.escape()
        }
        check("the application has the run icon") {
          // A rendered comment is one block above the code, so the line of the icon is not the line of the text.
          open("src/main/java/org/restudio/cases/CasesApplication.java")
          waitFor("The class and the main method have the icon", 60.seconds, getter = { runIcons() }) { it.size == 2 }
        }
        check("an unknown property is a problem") {
          val editor = open("src/main/resources/application.properties")
          val original = editor.text
          editor.text = "${original}server.prot=1\n"
          waitFor("The problem shows", 60.seconds, getter = { problems(editor) }) { found -> found.any { "Cannot resolve configuration property 'server.prot'" in it } }
          waitFor("The other properties have no problem", 20.seconds, getter = { problems(editor) }) { it.size == 1 }
          expect(false, ui.xx("//div[@class='EditorNotificationPanel']").list().any { panel -> "IntelliJ IDEA" in panel.getAllTexts().joinToString(" ") { it.text } }, "The banner of another IDE")
          editor.text = original
        }
        checkInActiveWindow(this@run, "completion offers the properties") {
          val editor = open("src/main/resources/application.properties")
          val original = editor.text
          editor.text = "${original}server.po"
          editor.moveCaretToOffset(editor.text.length)
          waitFor("The list has the property", 60.seconds, interval = 3.seconds, getter = {
            if (lookupItems().isEmpty()) editor.action("CodeCompletion")
            Thread.sleep(1500)
            lookupItems()
          }) { items -> items.any { "server.port" in it } }
          editor.escape()
          editor.text = original
        }
        check("the bean graph shows the beans") {
          showToolWindow("SpringBeanGraph")
          // The graph is a web page, so its texts are not in the component tree.
          waitForText("//div[@class='InternalDecoratorImpl']", "CasesApplication", "All packages", "All profiles", timeout = 60.seconds)
          waitFor("The browser shows", 60.seconds) { ui.xx("//div[contains(@class, 'Jcef') or contains(@class, 'Cef')]").list().isNotEmpty() }
        }
        paintWindows("spring")
      }
    }
  }
}
