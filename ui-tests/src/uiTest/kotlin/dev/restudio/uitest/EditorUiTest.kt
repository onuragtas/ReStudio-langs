package dev.restudio.uitest

import com.intellij.driver.client.Driver
import com.intellij.driver.sdk.ui.components.common.JEditorUiComponent
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForProjectOpen
import dev.restudio.data.ui.UiTestIde
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The editor functions that work the same in each language, with the real language server. */
class EditorUiTest {
  @Test
  fun go() = run(EditorSamples.go)

  @Test
  fun php() = run(EditorSamples.php)

  @Test
  fun typescript() = run(EditorSamples.typescript)

  @Test
  fun csharp() = run(EditorSamples.csharp)

  /** A method that an interface declares, with its parameters on the next line. The interface is in the project or in a library. */
  @Test
  fun csharpInterfaceMethod() {
    val project = UiTestIde.newProject("editor-interface").writeFiles(mapOf(
      "Shop.csproj" to EditorSamples.csharp.files.getValue("Shop.csproj"),
      "Handler.cs" to """
namespace Shop;

public interface IHandler<TIn, TOut>
{
    Task<TOut> Handle(TIn request, CancellationToken token);
}

public class Handler : IHandler<string, List<int>>
{
    public async Task<List<int>> Handle(
        string request, CancellationToken token)
    {
        await Task.Yield();
        return [request.Length];
    }
}

public class ByLength : IComparer<string>
{
    public int Compare(
        string? left, string? right)
    {
        return (left?.Length ?? 0) - (right?.Length ?? 0);
    }
}
""",
      "Program.cs" to """
namespace Shop;

public static class Program
{
    public static async Task Main()
    {
        var handler = new Handler();
        await handler.Handle("a", default);
        Console.WriteLine(new ByLength().Compare("a", "b"));
    }
}
""",
    ))
    UiTestIde.run("editor-interface", project) {
      waitForProjectOpen(3.minutes)
      checks("editor-interface") {
        check("go to declaration") { waitForServer("Program.cs", "handler.Handle(", "Handle", Place("Handler.cs", 10)) }
        for ((context, word, usage) in listOf(Triple("List<int>> Handle(", "Handle", "handler.Handle(\"a\", default)"), Triple("int Compare(", "Compare", "Compare(\"a\", \"b\")"))) {
          for (round in 1..5) check("link click $round on $word shows its use") {
            val editor = open("Handler.cs")
            editor.moveCaretToOffset(editor.offsetOf("namespace Shop"))
            val start = editor.offsetOf(context, word)
            editor.linkHoverAndClick(start, start + word.length - 1)
            waitFor("The popup has the use", 15.seconds, getter = { usagesInPopup() }) { rows -> rows.any { usage.compact() in it.compact() } }
            editor.escape()
          }
        }
      }
    }
  }

  private fun run(sample: EditorSample) {
    val project = UiTestIde.newProject("editor-${sample.name}").writeFiles(sample.files)
    UiTestIde.run("editor-${sample.name}", project) {
      waitForProjectOpen(3.minutes)
      checks("editor-${sample.name}") { editorChecks(this@run, sample) }
    }
  }

  private fun Checks.editorChecks(driver: Driver, sample: EditorSample) = with(driver) {
    check("go to declaration") { waitForServer(sample.file, sample.use.context, sample.use.word, sample.declaration) }
    val editor = open(sample.file)
    val original = sample.files.getValue(sample.file).trim() + "\n"
    // No step here changes the code. A click that changes it is a bug.
    fun check(name: String, block: () -> Any?) = this@editorChecks.check(name) {
      block()
      expect(original, open(sample.file).text, "The code after the step")
    }
    fun middle(word: Word) = editor.offsetOf(word.context, word.word) + word.word.length / 2

    check("no false problem") {
      waitFor("The editor has no problem", 60.seconds, getter = { problems(editor) }, checker = { it.isEmpty() })
    }
    for (word in sample.words) check("double click selects '${word.word}' in '${word.context}'") {
      editor.removeSelection()
      editor.clickAt(middle(word), times = 2)
      editor.waitForSelection(word.word)
    }
    check("triple click selects the line") {
      val line = editor.getLineText(editor.getLineNumber(sample.declared.context)).trim()
      // On a slow computer, the third click can come too late and count as a new one.
      waitFor("The selection is '$line'", 30.seconds, interval = 2.seconds, getter = { editor.getSelection()?.trim() }) {
        (it == line).also { done -> if (!done) editor.clickAt(middle(sample.declared), times = 3) }
      }
    }
    check("extend selection starts with the word") {
      editor.removeSelection()
      editor.pointAt(middle(sample.declared))
      editor.action("EditorSelectWord")
      waitFor("The word is selected", 10.seconds, getter = { editor.getSelection() }, checker = { it == sample.declared.word })
      editor.action("EditorSelectWord")
      waitFor("The selection is larger, and it is not the file", 10.seconds, getter = { editor.getSelection() }) {
        it != null && it.length > sample.declared.word.length && it.length < editor.text.length - 1
      }
      editor.removeSelection()
    }
    check("link click on a use goes to the declaration") {
      open(sample.file).linkClickAt(middle(sample.use))
      waitFor("The editor is at ${sample.declaration}", 30.seconds, getter = { currentPlace() }, checker = { it == sample.declaration })
    }
    for (link in sample.paths) check("link click on the path '${link.text.context}' opens ${link.target}") {
      val source = open(link.file)
      source.linkClickAt(source.offsetOf(link.text.context, link.text.word) + link.text.word.length / 2)
      waitFor("The editor has ${link.target}", 30.seconds, getter = { currentPlace()?.file }, checker = { it == link.target })
    }
    check("link click on a declaration shows the usages") {
      val current = open(sample.file)
      current.linkClickAt(middle(sample.declared))
      expect(original, current.text, "The code after the click")
      // The table paints a match in parts, so this compares without the blanks.
      waitFor("The popup has the usages ${sample.usages}", 30.seconds, getter = { usagesInPopup() }) { rows ->
        sample.usages.all { usage -> rows.any { usage.compact() in it.compact() } }
      }
      current.escape()
      expect(Place(sample.file.substringAfterLast('/'), current.getLineNumber(sample.declared.context)), currentPlace(), "The place after the click")
    }
    check("the comments are rendered") {
      waitFor("The comments are rendered", 30.seconds, getter = { editor.renderedComments().size }, checker = { it == sample.comments })
    }
    check("the breadcrumbs and the sticky lines show the block") {
      editor.clickAt(editor.offsetOf(sample.inBlock))
      waitFor("The breadcrumbs show ${sample.crumbs}", 30.seconds, getter = { breadcrumbs() }) { shown ->
        sample.crumbs.all { name -> shown.any { name in it } }
      }
      waitFor("A sticky line shows", 30.seconds) { ui.xx("//div[@class='StickyLineComponent']").list().isNotEmpty() }
    }
    paintWindows("editor-${sample.name}")
    editChecks(driver, sample)
  }

  /** The steps that change the code. Each one brings the code back at its end. */
  private fun Checks.editChecks(driver: Driver, sample: EditorSample) = with(driver) {
    fun edit(name: String, edit: Edit, active: Boolean = false, block: (JEditorUiComponent, Int) -> Any?) = checkIf(active, driver, name) {
      val editor = open(sample.file)
      val before = editor.text
      val line = before.indexOf('\n', before.indexOf(edit.after)) + 1
      try {
        editor.text = before.substring(0, line) + edit.code + "\n" + before.substring(line)
        editor.pointAt(line + edit.code.length)
        runCatching { block(editor, line) }.onFailure { paintWindows("edit-${sample.name}-${edit.expected.trim().filter(Char::isLetter)}") }.getOrThrow()
      }
      finally {
        editor.escape()
        editor.text = before
      }
    }
    this@editChecks.check("quick documentation shows the comment") {
      val editor = open(sample.file)
      editor.pointAt(editor.offsetOf(sample.use.context, sample.use.word) + 1)
      editor.action("QuickJavaDoc")
      waitFor("The documentation has '${sample.documentation}'", 30.seconds, getter = { popupText() }, checker = { sample.documentation.compact() in it.compact() })
      editor.escape()
    }
    edit("completion offers '${sample.completion.expected}'", sample.completion, active = true) { editor, _ ->
      val written = sample.completion.code.substringBeforeLast(sample.completion.code.takeLastWhile(Char::isLetter)) + sample.completion.expected
      waitFor("The list has '${sample.completion.expected}'", 60.seconds, interval = 3.seconds, getter = {
        if (lookupItems().isEmpty()) editor.action("CodeCompletion")
        Thread.sleep(1500)
        // The IDE writes a single item into the code without a list.
        lookupItems() + editor.text.lines().filter { it.trim().startsWith(written.trim()) }
      }) { items -> items.any { sample.completion.expected in it } }
    }
    edit("a wrong name is a problem", sample.problem) { editor, _ ->
      waitFor("A problem names '${sample.problem.expected}'", 60.seconds, getter = { problems(editor) }) { found -> found.any { sample.problem.expected in it } }
    }
    sample.unformatted?.let { wrong ->
      edit("reformat code", wrong) { editor, _ ->
        editor.action("ReformatCode")
        waitFor("The line has its indent", 30.seconds, getter = { editor.text.lines().filter { wrong.expected.trim().compact() in it.compact() } }, checker = { it == listOf(wrong.expected) })
      }
    }
  }

  private fun Checks.checkIf(active: Boolean, driver: Driver, name: String, block: () -> Any?) =
    if (active) checkInActiveWindow(driver, name, block) else check(name, block)

  /** A slow computer handles the clicks late. The second check makes sure that nothing changes the selection after that. */
  private fun JEditorUiComponent.waitForSelection(expected: String) {
    waitFor("The selection is '$expected'", 10.seconds, getter = { getSelection()?.trim() }) { it == expected }
    Thread.sleep(500)
    expect(expected, getSelection()?.trim(), "The selection")
  }
}
