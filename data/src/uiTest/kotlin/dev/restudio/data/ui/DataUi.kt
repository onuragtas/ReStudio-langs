package dev.restudio.data.ui

import com.intellij.driver.model.OnDispatcher

import com.intellij.driver.client.Driver
import com.intellij.driver.sdk.closeToolWindow
import com.intellij.driver.sdk.openToolWindow
import com.intellij.driver.sdk.ui.Finder
import com.intellij.driver.sdk.ui.components.UiComponent
import com.intellij.driver.sdk.ui.components.elements.JTableUiComponent
import com.intellij.driver.sdk.ui.components.elements.JTreeUiComponent
import com.intellij.driver.sdk.ui.components.elements.table
import com.intellij.driver.sdk.ui.components.elements.tree
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForProjectOpen
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The page objects and the steps that the data UI tests share. */

/** Waits for the project, closes the "Project" tool window that the tests do not use, and opens the "Databases" tool window. */
fun Driver.openDatabases(): JTreeUiComponent {
  waitForProjectOpen(3.minutes)
  // On a slow computer the tool window is registered some time after the project opens. Until then the lookup fails.
  // "Project" uses the same place and can open after "Databases", so this repeats until "Databases" stays.
  var stable = 0
  waitFor("The Databases tool window stays open", 2.minutes, interval = 1.seconds) {
    val open = ui.xx(DATABASES_TREE).list().isNotEmpty() && ui.xx("//div[@class='ProjectViewTree']").list().isEmpty()
    if (open) {
      stable++
    }
    else {
      stable = 0
      runCatching {
        closeToolWindow("Project")
        openToolWindow("Databases")
      }
    }
    stable >= 4
  }
  return databasesTree()
}

private const val DATABASES_TREE = "//div[@class='DataExplorer']//div[@class='Tree']"

fun Driver.databasesTree(): JTreeUiComponent = ui.tree(DATABASES_TREE)

/** A button of a toolbar. The text is the action text, for example "Submit Changes". */
fun Finder.action(text: String): UiComponent =
  x("//div[(@class='ActionButton' or @class='ActionButtonWithText') and @accessiblename='$text']")

/** Expands the rows of [path] one by one. Each row loads its children in the background. */
fun JTreeUiComponent.open(vararg path: String) {
  for (i in path.indices) {
    val part = path.copyOfRange(0, i + 1)
    waitFor("The tree shows ${part.joinToString(" / ")}", 60.seconds) { findExpandedPath(*part, fullMatch = false) != null }
    if (i < path.lastIndex) expandPath(*part, fullMatch = false)
  }
}

/** The result table of a data editor or a console. */
fun Finder.dataTable(xpath: String): JTableUiComponent = table(xpath)

/** Waits until [table] shows [rows] rows. */
fun waitRows(table: JTableUiComponent, rows: Int) {
  waitFor("The table shows $rows rows", 30.seconds, getter = { table.rowCount() }, checker = { it == rows })
}

@com.intellij.driver.client.Remote("javax.swing.JTextField")
interface SwingTextField {
  fun postActionEvent()
}

@com.intellij.driver.client.Remote("javax.swing.JTabbedPane")
interface SwingTabbedPane {
  fun getTabCount(): Int
}

/**
 * Sets the text of a text field and runs its action, as Enter does.
 * The test does not use the keyboard, because the IDE window can be in the background.
 */
fun UiComponent.enterText(value: String) {
  driver.withContext(com.intellij.driver.model.OnDispatcher.EDT) {
    driver.cast(component, SwingTextComponent::class).setText(value)
    driver.cast(component, SwingTextField::class).postActionEvent()
  }
}

@com.intellij.driver.client.Remote("javax.swing.text.JTextComponent")
interface SwingTextComponent {
  fun setText(text: String)
  fun getText(): String
}

/** The number of tabs of a [javax.swing.JTabbedPane]. */
fun UiComponent.tabCount(): Int = driver.withContext(com.intellij.driver.model.OnDispatcher.EDT) {
  driver.cast(component, SwingTabbedPane::class).getTabCount()
}

/** The table of the open data editor. */
fun Finder.editorTable(): JTableUiComponent = dataTable("//div[@class='EditorsSplitters']//div[@class='JBTable']")

/** The WHERE box of the open data editor. */
fun Finder.whereField(): UiComponent =
  x("//div[@class='EditorsSplitters']//div[@class='JBLabel' and @visible_text='WHERE']/following-sibling::div[@class='JBTextField'][1]")

/** Sets the text of a text component and does not run its action. */
fun UiComponent.enterTextOnly(value: String) {
  driver.withContext(com.intellij.driver.model.OnDispatcher.EDT) {
    driver.cast(component, SwingTextComponent::class).setText(value)
  }
}

/**
 * Clicks the toggle button [text] until it is on. A toolbar can move while a result loads, so one click can miss.
 */
fun Finder.toggleOn(text: String) {
  val button = action(text)
  fun selected() = button.driver.withContext(com.intellij.driver.model.OnDispatcher.EDT) {
    button.driver.cast(button.component, SwingActionButton::class).isSelected()
  }
  var clicks = 0
  waitFor("The toggle '$text' is on", 30.seconds) {
    if (!selected()) {
      clicks++
      if (clicks <= 3) {
        button.click()
      }
      else {
        // The test logs it, so a person can check the button by hand.
        println("toggleOn: $clicks mouse clicks did not switch '$text' on, the test calls ActionButton.click()")
        button.driver.withContext(com.intellij.driver.model.OnDispatcher.EDT) {
          button.driver.cast(button.component, SwingActionButton::class).click()
        }
      }
    }
    selected()
  }
  println("toggleOn: '$text' is on after $clicks clicks")
}

@com.intellij.driver.client.Remote("com.intellij.openapi.actionSystem.impl.ActionButton")
interface SwingActionButton {
  fun isSelected(): Boolean
  fun click()
}

/** The area of the open editors, with their tabs. */
fun Finder.editors(): UiComponent = x("//div[@class='EditorsSplitters']")

/** A component of the open editor. [condition] is an XPath condition. */
fun Finder.inEditor(condition: String): UiComponent = x("//div[@class='EditorsSplitters']//div[$condition]")

/** The label of the open editor that contains [text]. */
fun Finder.label(text: String): UiComponent = inEditor("@class='JBLabel' and contains(@visible_text, '$text')")

/** The ORDER BY box of the open data editor. */
fun Finder.orderByField(): UiComponent =
  x("//div[@class='EditorsSplitters']//div[@class='JBLabel' and @visible_text='ORDER BY']/following-sibling::div[@class='JBTextField'][1]")

/** Hides the "Databases" tool window. */
fun Driver.hideDatabases() = closeToolWindow("Databases")

/** The tab of an editor. Its color shows if the window has the focus. */
fun Finder.editorTab(name: String): UiComponent = inEditor("@class='EditorTabLabel' and contains(@accessiblename, '$name')")

/** Adds a row to the data editor. A click can get lost while the editor builds its toolbar, so this tries again. */
fun Driver.addRow(table: JTableUiComponent) {
  val rows = table.rowCount()
  waitFor("The table has a new row", 30.seconds, interval = 5.seconds) {
    if (table.rowCount() == rows) ui.action("Add Row").click()
    Thread.sleep(1000)
    table.rowCount() == rows + 1
  }
}

/**
 * Submits the changes until [written] is true. The button gets active some time after the change, and a click before that
 * does nothing. A second click after the write is harmless, because the button is then off.
 */
fun Driver.submitUntil(message: String, written: () -> Boolean) {
  waitFor(message, 60.seconds, interval = 3.seconds) {
    if (!written()) ui.action("Submit Changes").click()
    Thread.sleep(1000)
    written()
  }
}

/** Clicks the toolbar button [button] until [done] is true. A button gets active some time after the change that allows it. */
fun Driver.clickUntil(button: String, message: String, done: () -> Boolean) {
  waitFor(message, 60.seconds, interval = 3.seconds) {
    if (!done()) ui.action(button).click()
    Thread.sleep(1000)
    done()
  }
}

/** Opens the dialog of a new connection. The tool window can drop a click while it loads, so this tries again. */
fun Driver.openConnectionDialog() {
  waitFor("The connection dialog opens", 60.seconds, interval = 3.seconds) {
    if (ui.xx("//div[@title='New Connection']").list().isEmpty()) ui.action("New Connection…").click()
    Thread.sleep(1000)
    ui.xx("//div[@title='New Connection']").list().isNotEmpty()
  }
}

@com.intellij.driver.client.Remote("javax.swing.JTabbedPane")
interface RemoteTabbedPane {
  fun indexOfTab(title: String): Int
  fun setSelectedIndex(index: Int)
}

/** Selects the tab [title] of the tabbed panes of the editors that have it. */
fun com.intellij.driver.client.Driver.selectTab(title: String) {
  val panes = ui.xx("//div[@class='EditorsSplitters']//div[@class='JBTabbedPane']").list()
  withContext(OnDispatcher.EDT) {
    for (pane in panes) {
      val tabs = cast(pane.component, RemoteTabbedPane::class)
      val index = tabs.indexOfTab(title)
      if (index >= 0) tabs.setSelectedIndex(index)
    }
  }
}
