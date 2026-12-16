package dev.restudio.uitest

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.utility
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.toggleLineBreakpoint
import com.intellij.driver.sdk.ui.components.common.JEditorUiComponent
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForProjectOpen
import dev.restudio.data.ui.UiTestIde
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Completes and evaluates expressions in the Evaluate window, with the real debugger and the real language server. */
class EvaluateUiTest {
  @Test
  fun go() = run(EvaluateSamples.go)

  @Test
  fun csharp() = run(EvaluateSamples.csharp)

  @Test
  fun php() = run(EvaluateSamples.php)

  @Test
  fun typescript() = run(EvaluateSamples.typescript)

  private fun run(sample: EvaluateSample) {
    val program = sample.program
    val project = UiTestIde.newProject("evaluate-${program.name}").writeFiles(program.files)
    UiTestIde.run("evaluate-${program.name}", project) {
      waitForProjectOpen(3.minutes)
      checks("evaluate-${program.name}") { evaluateChecks(this@run, sample) }
    }
  }

  private fun Checks.evaluateChecks(driver: Driver, sample: EvaluateSample) = with(driver) {
    val program = sample.program
    val editor = open(program.file)
    val stop = Place(program.file.substringAfterLast('/'), editor.getLineNumber(program.breakpoint))
    check("debug stops at the breakpoint") {
      toggleLineBreakpoint(program.file, stop.line - 1)
      fun start() = clickRunIcon(open(program.startFile).getLineNumber(program.start), "Debug")
      start()
      // The first session of a new computer installs the debugger and tells the user to start again.
      var starts = 1
      waitFor("The program stops at $stop", 4.minutes, interval = 3.seconds, getter = {
        if (suspendedAt() == null && notifications().count { "again after the install" in it } == starts) {
          Thread.sleep(10_000)
          start()
          starts++
        }
        suspendedAt()
      }, checker = { it == stop })
    }
    val source = open(program.file)
    // The action is off until the debugger shows the frame.
    waitFor("The Evaluate action is on", 30.seconds, interval = 1.seconds) { runCatching { source.action("EvaluateExpression") }.isSuccess }
    val field = evaluateField()
    for ((typed, expected) in sample.completions) checkInActiveWindow(driver, "'$typed' offers $expected") {
      waitFor("The list has $expected", 2.minutes, interval = 1.seconds, getter = {
        field.escape()
        field.type(typed)
        // The list opens by itself.
        runCatching { waitFor("The list opens", 8.seconds, interval = 300.milliseconds) { lookupItems().isNotEmpty() || field.text != typed } }
        // The IDE writes a single item into the field without a list.
        lookupItems().ifEmpty { listOf(field.text) }
      }, checker = { items -> expected.all { name -> items.any { name in it } } })
    }
    for ((expression, expected) in sample.results) check("'$expression' is $expected") {
      field.escape()
      field.text = expression
      clickEvaluate()
      waitFor("The result has $expected", 40.seconds, interval = 500.milliseconds, getter = { evaluateResult() }, checker = { expected.compact() in it.compact() })
    }
    check("the variables of the frame have the new value ${sample.changed}") {
      waitFor("The variables have ${sample.changed}", 30.seconds, interval = 500.milliseconds, getter = { firstVariables() }, checker = { sample.changed.compact() in it.compact() })
    }
    sample.view?.let { (expression, expected) ->
      check("the link View of '$expression' opens $expected") {
        field.escape()
        field.text = expression
        clickEvaluate()
        val trees = ui.xx("$EVALUATE//div[@class='XDebuggerTree']")
        val (tree, link) = waitFor("The value has the link", 40.seconds, interval = 500.milliseconds, getter = {
          trees.list().firstNotNullOfOrNull { tree -> tree.getAllTexts().firstOrNull { it.text.trim() == "View" }?.let { tree to it } }
        }, checker = { it != null }, errorMessage = { "The window has: ${evaluateResult()}" })!!
        tree.postClick(link.point)
        waitFor("The window has $expected", 30.seconds, interval = 500.milliseconds, getter = {
          ui.xx("//div[@class='VisualizedTextPanel']//div[@class='EditorComponentImpl']", JEditorUiComponent::class.java).list().joinToString(" ") { it.text }
        }, checker = { expected.compact() in it.compact() })
      }
    }
    check("the source file does not change") { expect(program.files.getValue(program.file).trim(), open(program.file).text.trim(), "The text") }
    paintWindows("evaluate-${program.name}")
  }
}

private const val EVALUATE = "//div[@class='MyDialog' and @title='Evaluate']"

private fun Driver.evaluateField(): JEditorUiComponent {
  val field = ui.x("$EVALUATE//div[@class='EditorComponentImpl']", JEditorUiComponent::class.java)
  waitFor("The Evaluate window opens", 30.seconds) { field.present() }
  return field
}

private fun Driver.clickEvaluate() = ui.x("$EVALUATE//div[contains(@class, 'Button') and @visible_text='Evaluate']").let { it.postClick(java.awt.Point(8, 8)) }

private fun Driver.evaluateResult(): String =
  ui.xx("$EVALUATE//div[@class='XDebuggerTree']").list().joinToString(" ") { tree -> tree.getAllTexts().joinToString(" ") { it.text } }

/** Types [text] through the handlers of the editor, one character after the other. The window does not need the focus. */
fun JEditorUiComponent.type(text: String, clear: Boolean = true) {
  if (clear) this.text = ""
  text.forEach { c ->
    driver.withContext(OnDispatcher.EDT) {
      val context = driver.utility(RemoteDataManager::class).getInstance().getDataContext(component)
      driver.utility(RemoteTypedAction::class).getInstance().actionPerformed(driver.cast(editor, RemoteEditor::class), c, context)
    }
    Thread.sleep(60)
  }
}

@Remote("com.intellij.openapi.editor.actionSystem.TypedAction")
private interface RemoteTypedAction {
  fun getInstance(): RemoteTypedAction
  fun actionPerformed(editor: RemoteEditor, char: Char, context: RemoteDataContext)
}

@Remote("com.intellij.openapi.editor.Editor")
private interface RemoteEditor

@Remote("com.intellij.ide.DataManager")
private interface RemoteDataManager {
  fun getInstance(): RemoteDataManager
  fun getDataContext(component: com.intellij.driver.sdk.ui.remote.Component): RemoteDataContext
}

@Remote("com.intellij.openapi.actionSystem.DataContext")
private interface RemoteDataContext

class EvaluateSample(
  val program: DebugSample,
  /** A typed text, and names that the visible rows of the list must have. */
  val completions: List<Pair<String, List<String>>>,
  /** An expression and a part of its result. */
  val results: List<Pair<String, String>>,
  /** A variable and its value after [results]. */
  val changed: String,
  /** A variable whose value has the link "View", and a part of the text that the link opens. */
  val view: Pair<String, String>? = null,
)

object EvaluateSamples {
  val go = EvaluateSample(
    DebugSample(
      name = "go",
      files = mapOf(
        "go.mod" to "module example.com/shop\n\ngo 1.24",
        "rules/rules.go" to """
package rules

type Basket struct {
	Owner string
	Count int
}

func (b *Basket) HasItems() bool { return b.Count > 0 }

func (b Basket) Label() string { return "basket of " + b.Owner }

func IsMember(owner string) bool { return len(owner) > 3 }
""",
        "main.go" to """
package main

import (
	"fmt"

	"example.com/shop/rules"
)

func main() {
	basket := &rules.Basket{Owner: "alice", Count: 2}
	fmt.Println(basket.Label(), basket.HasItems(), rules.IsMember(basket.Owner))
	payload := []byte("{\"city\": \"Bursa\"}")
	count := 1
	name := "alice"
	var limit any = 40
	double := func(n int) int { return n * 2 }
	fmt.Println(basket.Count, len(payload), count, name, limit, double(4))
}
""",
      ),
      file = "main.go",
      start = "func main()",
      breakpoint = "fmt.Println(basket.Count, ",
      variable = "",
    ),
    completions = listOf(
      "bas" to listOf("basket"),
      "basket." to listOf("Owner", "Count", "HasItems", "Label"),
      "rules." to listOf("IsMember"),
    ),
    results = listOf(
      "basket.Count + 1" to "3",
      "rules.IsMember(basket.Owner)" to "true",
      "basket.Label()" to "basket of alice",
      "basket.Wrong" to "has no member Wrong",
      "count = 5" to "5",
      "count += 70" to "75",
      "count++" to "76",
      "name = basket.Owner + \"-new\"" to "alice-new",
      "name + \"-again\"" to "alice-new-again",
      "basket.Owner = name" to "alice-new",
      "basket.Label()" to "basket of alice-new",
      "limit.(int) + 2" to "42",
      "double(60)" to "120",
      "rules.IsMember(\"a\" + \"b\") == false && rules.IsMember(name + \"b\")" to "true",
      "panic(\"stop\")" to "cannot start a panic",
      "func() int { return 1 }()" to "cannot run a new function",
    ),
    changed = "count = 76",
    view = "payload" to "\"city\": \"Bursa\"",
  )

  val csharp = EvaluateSample(
    DebugSample(
      name = "csharp",
      files = mapOf(
        "Shop.csproj" to """
<Project Sdk="Microsoft.NET.Sdk">
  <PropertyGroup>
    <OutputType>Exe</OutputType>
    <TargetFramework>net10.0</TargetFramework>
    <Nullable>enable</Nullable>
    <ImplicitUsings>enable</ImplicitUsings>
  </PropertyGroup>
</Project>
""",
        "MemberRules.cs" to """
namespace Shop.Rules;

internal static class MemberRules
{
    public static bool IsMember(string memberCode) => memberCode.Length > 3;
}
""",
        "Program.cs" to """
using System.Globalization;
using Shop.Rules;

namespace Shop.App;

public static class Program
{
    public static void Main()
    {
        var memberCode = "4020117";
        var prices = new List<int> { 10, 2, 5 };
        Console.WriteLine(MemberRules.IsMember(memberCode));
        var payload = System.Text.Encoding.UTF8.GetBytes("{\"city\": \"Bursa\"}");
        var count = 1;
        object limit = 40;
        object ratio = 1.25;
        string[] names = { "a", "b" };
        int Double(int n) => n * 2;
        Console.WriteLine(prices.Count + payload.Length + count + Double(4));
        Console.WriteLine($"{limit} {ratio} {names.Length}");
    }
}
""",
      ),
      file = "Program.cs",
      start = "public static void Main()",
      breakpoint = "Console.WriteLine(prices.Count + ",
      variable = "",
    ),
    completions = listOf(
      "mem" to listOf("memberCode"),
      "memberCode." to listOf("Length"),
      "memberCode.Sub" to listOf("Substring"),
      "MemberRules." to listOf("IsMember"),
      "prices." to listOf("Count"),
      "prices.Whe" to listOf("Where"),
    ),
    results = listOf(
      "memberCode" to "4020117",
      "MemberRules.IsMember(memberCode)" to "true",
      "memberCode.Length" to "7",
      "long.TryParse(memberCode, NumberStyles.None, CultureInfo.InvariantCulture, out var id) && id > 0" to "true",
      "prices.Where(p => p > 4).Sum()" to "15",
      "wrongName" to "wrongName",
      "count = 5" to "5",
      "count += 70" to "75",
      "count++; count" to "76",
      "memberCode = memberCode + \"-new\"" to "4020117-new",
      "memberCode.Length * 3" to "33",
      "prices = new List<int> { 400, 44 }; prices.Sum()" to "444",
      "throw new InvalidOperationException(\"stop\")" to "InvalidOperationException",
      "int Triple(int n) => n * 3; Triple(count)" to "228",
      "Double(60)" to "120",
      "(int)limit + 2" to "42",
      "(double)ratio * 2" to "2.5",
      "limit.Equals(40)" to "true",
      "limit = 7; (int)limit + 2" to "9",
      "limit = \"text\"" to "text",
      "names = new[] { \"one\" }; names.Length + 10" to "11",
      "names[0] + names.Length" to "one1",
    ),
    changed = "count = 76",
    view = "payload" to "\"city\": \"Bursa\"",
  )

  val php = EvaluateSample(
    DebugSample(
      name = "php",
      files = mapOf(
        "composer.json" to """{"name": "example/shop"}""",
        "Basket.php" to """
<?php

class Basket
{
    public function __construct(public string ${'$'}owner, public int ${'$'}count) {}

    public function hasItems(): bool
    {
        return ${'$'}this->count > 0;
    }
}
""",
        "shop.php" to """
<?php

require __DIR__ . "/Basket.php";

${'$'}basket = new Basket("alice", 2);
${'$'}payload = "{\"city\":\n\"Bursa\"}";
${'$'}count = 1;
echo ${'$'}basket->count, "\n";
""",
      ),
      file = "shop.php",
      start = "<?php",
      breakpoint = "echo \$basket->count",
      variable = "",
      breakpointsWhileRunning = false,
    ),
    completions = listOf(
      "\$bas" to listOf("basket"),
      "\$basket->" to listOf("owner", "count", "hasItems"),
    ),
    results = listOf(
      "\$basket->hasItems()" to "true",
      "\$basket->count + 1" to "3",
      "\$count = 5" to "5",
      "\$count += 70; \$count + 100" to "175",
      "function triple(\$n) { return \$n * 3; } triple(\$count)" to "225",
      // A second declaration of one name would end the PHP process.
      "function triple(\$n) { return \$n * 3; } triple(\$count + 1)" to "228",
      "\$half = fn(\$n) => \$n / 2; \$half(84)" to "42",
      "throw new RuntimeException('stop now')" to "stop now",
      "foreach ([1, 2] as \$n) { \$count += \$n; } \$count" to "78",
    ),
    changed = "\$count = 78",
    view = "\$payload" to "\"city\": \"Bursa\"",
  )

  val typescript = EvaluateSample(
    DebugSample(
      name = "typescript",
      files = mapOf(
        "package.json" to """
{
  "name": "shop",
  "private": true,
  "type": "module",
  "scripts": {
    "start": "node src/main.ts"
  }
}
""",
        "tsconfig.json" to """{"compilerOptions": {"target": "ES2022", "module": "ESNext", "moduleResolution": "bundler", "strict": true}, "include": ["src"]}""",
        "src/main.ts" to """
const prices: number[] = [10, 2, 5]
const owner = 'alice'
const payload = '{"city": "Bursa"}'
let count = 1
console.log(owner, prices.length, count)
""",
      ),
      file = "src/main.ts",
      start = "\"start\"",
      breakpoint = "console.log(owner",
      variable = "",
      startFile = "package.json",
    ),
    completions = listOf("pri" to listOf("prices"), "owner." to listOf("length"), "owner.toU" to listOf("toUpperCase")),
    results = listOf(
      "prices.filter(p => p > 4).length" to "2",
      "owner.toUpperCase()" to "ALICE",
      "count = 5" to "5",
      "count += 70" to "75",
      "function triple(n) { return n * 3 } triple(count)" to "225",
      "function triple(n: number): number { return n * 3 } count = 76; triple(count)" to "228",
      "const half: number = count / 2; half as number" to "38",
      "new Number(40) + 2" to "42",
      "throw new Error('stop now')" to "stop now",
    ),
    changed = "count = 76",
    view = "payload" to "\"city\": \"Bursa\"",
  )
}
