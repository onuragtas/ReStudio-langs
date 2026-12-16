package dev.restudio.uitest

import com.intellij.driver.client.Driver
import com.intellij.driver.sdk.ui.components.common.JEditorUiComponent
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForProjectOpen
import dev.restudio.data.ui.UiTestIde
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The tools of the debugger that a developer uses each day, after the first stop: see [DebugUiTest] for the steps. */
class DebugToolsUiTest {
  @Test
  fun go() = run(WorkSamples.go)

  @Test
  fun csharp() = run(WorkSamples.csharp)

  @Test
  fun php() = run(WorkSamples.php)

  @Test
  fun typescript() = run(WorkSamples.typescript)

  private fun run(sample: WorkSample) {
    val program = sample.program
    val project = UiTestIde.newProject("work-${program.name}").writeFiles(program.files)
    UiTestIde.run("work-${program.name}", project) {
      waitForProjectOpen(3.minutes)
      checks("work-${program.name}") {
        workChecks(this@run, sample) { Files.writeString(project.resolve("go-on.txt"), "now") }
      }
    }
  }

  private fun Checks.workChecks(driver: Driver, sample: WorkSample, goOn: () -> Unit): Unit = with(driver) {
    val program = sample.program
    val editor = open(program.file)
    // The program can stop in an other file. Then the editor does not show this one.
    val lines = editor.text.lines()
    fun line(code: String) = lines.indexOfFirst { code in it } + 1
    fun place(code: String) = Place(program.file.substringAfterLast('/'), line(code))
    val stop = place(program.breakpoint)

    check("the program reads the text that the user types in the console") {
      addBreakpoint(program.file, stop.line)
      fun start() = clickRunIcon(open(program.startFile).getLineNumber(program.start), "Debug")
      start()
      var starts = 1
      waitFor("The program asks for the name", 4.minutes, interval = 3.seconds, getter = {
        if (notifications().count { "again after the install" in it } == starts) {
          Thread.sleep(10_000)
          start()
          starts++
        }
        consoleText()
      }, checker = { "name?" in it })
      expect(null, suspendedAt(), "The stop before the input")
      val console = ui.xx("//div[contains(@class, 'ConsoleView')]//div[@class='EditorComponentImpl']", JEditorUiComponent::class.java).list().single { "name?" in it.text }
      console.type("Ada\n", clear = false)
      waitForStop(stop)
      waitFor("The name is in the variables", 30.seconds, getter = { variables() }, checker = { "Ada" in it })
    }
    // Without a stop, each of the next checks only waits for its timeout.
    if (suspendedAt() == null) return
    check("a big array shows its first elements and groups") {
      waitFor("The array has groups", 30.seconds, getter = { variables(); openVariables() }, checker = { "[100…199]" in it && "[4900…4999]" in it })
    }
    check("a breakpoint that only logs does not stop a step over the function") {
      addBreakpoint(program.file, line(sample.inFunction), log = sample.log)
      open(program.file)
      clickDebugButton("Step Over")
      waitForStop(place(sample.afterCall))
      waitFor("The console has the text of the breakpoint", 10.seconds, getter = { sessionText() }, checker = { "logged 42" in it })
    }
    check("run to cursor stops at the cursor") {
      val cursor = place(sample.cursor)
      val source = open(program.file)
      source.goToPosition(cursor.line, 1)
      source.action("RunToCursor")
      waitForStop(cursor)
    }
    // An adapter that cannot stop a running program also takes no breakpoint from a running one.
    if (!sample.pauses) addBreakpoint(program.file, line(sample.conditional), condition = sample.condition)
    if (sample.pauses) check("pause stops the running program") {
      clickDebugButton("Resume Program")
      waitFor("The program waits", 20.seconds, getter = { sessionText() }, checker = { "waiting" in it })
      Thread.sleep(1000)
      expect(null, suspendedAt(), "The stop of the running program")
      clickDebugButton("Pause Program")
      // The frame of the project shows, also when the program stands in a library. A timer of Node has no such frame.
      waitFor("The program stops in the project", 30.seconds, getter = { suspendedAt() }, checker = { it != null && (sample.waitsInLibrary || it.file == stop.file) })
      // The IDE also opens the file of the library. It loses a click during this.
      Thread.sleep(3000)
      expect(true, sample.waitsInLibrary || suspendedAt()?.file == stop.file, "The frame stays")
    }
    check("a condition can call a function") {
      if (sample.pauses) addBreakpoint(program.file, line(sample.conditional), condition = sample.condition)
      goOn()
      clickDebugButton("Resume Program")
      waitForStop(place(sample.conditional))
      waitFor("The first value with two digits", 30.seconds, getter = { variables() }, checker = { sample.first.compact() in it.compact() })
    }
    val session = debugSession()
    check("the console shows the exit code") {
      clickDebugButton("Mute Breakpoints")
      clickDebugButton("Resume Program")
      waitFor("The session ends", 30.seconds) { debugSession()?.isStopped() != false }
      waitFor("The console has the exit code 3", 10.seconds, getter = { sessionText(session) }, checker = { "Process finished with exit code 3" in it })
    }
    check("the console keeps the lines of the program") {
      val text = sessionText(session)
      // The breakpoint writes its line between the two.
      expect(true, "name? Ada\n" in text && "\nhello Ada\ntotal 5042\nwaiting\n" in text, "The lines of the program in: $text")
    }
    paintWindows("work-${program.name}")
  }
}

/** A program that asks for a name, calls a function, waits for a file, and ends with the exit code 3. */
class WorkSample(
  /** The program. Its breakpoint is the line that calls a function. */
  val program: DebugSample,
  /** A line in the called function, after the value has its result. */
  val inFunction: String,
  /** The text `logged 42` for [inFunction]. */
  val log: String,
  /** The line after the call. */
  val afterCall: String,
  val cursor: String,
  /** A line in a loop. [condition] is true for the first time at the value [first]. */
  val conditional: String,
  val condition: String,
  val first: String,
  val pauses: Boolean = true,
  val waitsInLibrary: Boolean = false,
)

object WorkSamples {
  val go = WorkSample(
    DebugSample(
      name = "go",
      files = mapOf(
        "go.mod" to "module example.com/work\n\ngo 1.24",
        "main.go" to """
package main

import (
	"bufio"
	"fmt"
	"os"
	"strconv"
	"time"
)

func twice(value int) int {
	result := value * 2
	return result
}

func mark(value int) string {
	return "logged " + strconv.Itoa(value)
}

func digits(value int) int {
	return len(strconv.Itoa(value))
}

func main() {
	numbers := make([]int, 5000)
	fmt.Print("name? ")
	name, _ := bufio.NewReader(os.Stdin).ReadString('\n')
	total := twice(21)
	fmt.Print("hello ", name)
	total += len(numbers)
	_ = mark(total)
	fmt.Println("total", total)
	fmt.Println("waiting")
	for {
		if _, err := os.Stat("go-on.txt"); err == nil {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	for i := 0; i < 20; i++ {
		total += digits(i)
	}
	os.Exit(3)
}
""",
      ),
      file = "main.go",
      start = "func main()",
      breakpoint = "total := twice",
      variable = "",
    ),
    inFunction = "return result",
    log = "mark(result)",
    afterCall = "fmt.Print(\"hello",
    cursor = "fmt.Println(\"total\"",
    conditional = "total += digits",
    condition = "digits(i) > 1",
    first = "i = 10",
  )

  val csharp = WorkSample(
    DebugSample(
      name = "csharp",
      files = mapOf(
        "Work.csproj" to DebugSamples.csharp.files.getValue("Rounds.csproj"),
        "Program.cs" to """
namespace Work;

public static class Program
{
    private static int Twice(int value)
    {
        var result = value * 2;
        return result;
    }

    private static int Digits(int value) => value.ToString().Length;

    public static void Main()
    {
        var numbers = Enumerable.Range(0, 5000).ToList();
        Console.Write("name? ");
        var name = Console.ReadLine();
        var total = Twice(21);
        Console.WriteLine("hello " + name);
        total += numbers.Count;
        Console.WriteLine("total " + total);
        Console.WriteLine("waiting");
        while (!File.Exists("go-on.txt"))
        {
            Thread.Sleep(20);
        }
        for (var i = 0; i < 20; i++)
        {
            total += Digits(i);
        }
        Environment.Exit(3);
    }
}
""",
      ),
      file = "Program.cs",
      start = "public static void Main()",
      breakpoint = "var total = Twice",
      variable = "",
    ),
    inFunction = "return result",
    log = "$\"logged {result}\"",
    afterCall = "Console.WriteLine(\"hello",
    cursor = "Console.WriteLine(\"total",
    conditional = "total += Digits",
    condition = "i.ToString().Length > 1",
    first = "i = 10",
  )

  val php = WorkSample(
    DebugSample(
      name = "php",
      files = mapOf(
        "composer.json" to """{"name": "example/work"}""",
        "work.php" to """
<?php

function twice(int ${'$'}value): int
{
    ${'$'}result = ${'$'}value * 2;
    return ${'$'}result;
}

${'$'}numbers = range(0, 4999);
echo "name? ";
${'$'}name = trim(fgets(STDIN));
${'$'}total = twice(21);
echo "hello ", ${'$'}name, "\n";
${'$'}total += count(${'$'}numbers);
echo "total ", ${'$'}total, "\n";
echo "waiting\n";
while (!file_exists('go-on.txt')) {
    usleep(20000);
    clearstatcache();
}
for (${'$'}i = 0; ${'$'}i < 20; ${'$'}i++) {
    ${'$'}total += strlen((string) ${'$'}i);
}
exit(3);
""",
      ),
      file = "work.php",
      start = "<?php",
      breakpoint = "\$total = twice",
      variable = "",
    ),
    inFunction = "return \$result",
    log = "'logged ' . \$result",
    afterCall = "echo \"hello",
    cursor = "echo \"total",
    conditional = "\$total += strlen",
    condition = "strlen((string) \$i) > 1",
    first = "\$i = 10",
    pauses = false,
  )

  val typescript = WorkSample(
    DebugSample(
      name = "typescript",
      files = mapOf(
        "package.json" to """
{
  "name": "work",
  "private": true,
  "type": "module",
  "scripts": {
    "start": "node src/main.ts"
  }
}
""",
        "tsconfig.json" to DebugSamples.typescript.files.getValue("tsconfig.json"),
        "src/main.ts" to """
import { existsSync } from 'node:fs'
import { createInterface } from 'node:readline/promises'

function twice(value: number): number {
  const result = value * 2
  return result
}

async function main(): Promise<void> {
  const numbers = Array.from({ length: 5000 }, (_, i) => i)
  const input = createInterface({ input: process.stdin, output: process.stdout })
  const name = await input.question('name? ')
  input.close()
  let total = twice(21)
  console.log('hello ' + name)
  total += numbers.length
  console.log('total ' + total)
  console.log('waiting')
  while (!existsSync('go-on.txt')) {
    await new Promise(resolve => setTimeout(resolve, 20))
  }
  for (let i = 0; i < 20; i++) {
    total += String(i).length
  }
  process.exit(3)
}

await main()
""",
      ),
      file = "src/main.ts",
      start = "\"start\"",
      breakpoint = "let total = twice",
      variable = "",
      startFile = "package.json",
    ),
    inFunction = "return result",
    log = "'logged ' + result",
    afterCall = "console.log('hello",
    cursor = "console.log('total",
    conditional = "total += String",
    condition = "String(i).length > 1",
    first = "i = 10",
    waitsInLibrary = true,
  )
}
