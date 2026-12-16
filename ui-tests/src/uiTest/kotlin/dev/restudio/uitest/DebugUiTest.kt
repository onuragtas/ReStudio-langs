package dev.restudio.uitest

import com.intellij.driver.client.Driver
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.toggleLineBreakpoint
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForProjectOpen
import dev.restudio.data.ui.UiTestIde
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Runs and debugs a program from the icon in the gutter, with the real debugger. */
class DebugUiTest {
  @Test
  fun go() = run(DebugSamples.go)

  @Test
  fun csharp() = run(DebugSamples.csharp)

  @Test
  fun php() = run(DebugSamples.php)

  @Test
  fun typescript() = run(DebugSamples.typescript)

  private fun run(sample: DebugSample) {
    val project = UiTestIde.newProject("debug-${sample.name}").writeFiles(sample.files)
    UiTestIde.run("debug-${sample.name}", project) {
      waitForProjectOpen(3.minutes)
      checks("debug-${sample.name}") { debugChecks(this@run, sample) }
    }
  }

  private fun Checks.debugChecks(driver: Driver, sample: DebugSample) = with(driver) {
    val fileName = sample.file.substringAfterLast('/')
    val editor = open(sample.file)
    fun line(code: String) = editor.getLineNumber(code)
    val stop = Place(fileName, line(sample.breakpoint))

    fun start(item: String) = clickRunIcon(open(sample.startFile).getLineNumber(sample.start), item)

    check("the gutter has the run icon") {
      val icon = open(sample.startFile).getLineNumber(sample.start)
      waitFor("The run icon is on '${sample.start}'", 2.minutes, getter = { runIcons() }, checker = { icon in it }, errorMessage = { "Icons: $it, file: ${describe(sample.startFile)}" })
    }
    check("debug stops at the breakpoint") {
      toggleLineBreakpoint(sample.file, stop.line - 1)
      start("Debug")
      // The first session of a new computer installs the debugger and tells the user to start again.
      var starts = 1
      waitFor("The program stops at $stop", 4.minutes, interval = 3.seconds, getter = {
        if (suspendedAt() == null && notifications().count { "again after the install" in it } == starts) {
          Thread.sleep(10_000)
          start("Debug")
          starts++
        }
        suspendedAt()
      }, checker = { it == stop })
    }
    check("the variables show") {
      waitFor("The variable has the value ${sample.variable}", 30.seconds, getter = { variables() }, checker = { sample.variable.compact() in it.compact() })
    }
    check("step over goes to the next line") {
      clickDebugButton("Step Over")
      waitForStop(Place(fileName, stop.line + 1))
    }
    check("resume stops in the next round") {
      clickDebugButton("Resume Program")
      waitForStop(stop)
    }
    check("muted breakpoints do not stop the program") {
      clickDebugButton("Mute Breakpoints")
      waitFor("The breakpoints are muted", 10.seconds) { debugSession()?.areBreakpointsMuted() == true }
      clickDebugButton("Resume Program")
      waitFor("The program runs", 10.seconds) { suspendedAt() == null }
      // Each round of the program takes 300 ms.
      repeat(10) {
        Thread.sleep(500)
        expect(null, suspendedAt(), "The stop with muted breakpoints")
        expect(false, debugSession()?.isStopped(), "The end of the session")
      }
    }
    if (sample.breakpointsWhileRunning) check("the program stops again without the mute") {
      clickDebugButton("Mute Breakpoints")
      waitForStop(stop)
    }
    else check("the next session stops again without the mute") {
      // The IDE keeps the mute for the next session, so this takes it away first.
      clickDebugButton("Mute Breakpoints")
      clickDebugButton("Stop")
      waitFor("The session ends", 30.seconds) { debugSession()?.isStopped() != false }
      start("Debug")
      waitForStop(stop)
    }
    check("step over at the end of a function goes back to the caller") {
      val inside = Place(fileName, line(sample.inFunction))
      toggleLineBreakpoint(sample.file, inside.line - 1)
      // Without this, a program that runs away stops at the same line in the next round.
      toggleLineBreakpoint(sample.file, stop.line - 1)
      clickDebugButton("Resume Program")
      waitForStop(inside)
      val places = mutableListOf(inside)
      while (places.last() !in listOf(stop, stop.copy(line = stop.line + 1))) {
        if (places.size > 5) error("The program does not go back to $stop: $places")
        clickDebugButton("Step Over")
        // JavaScript stops two times in the line of a `return`: before the value and at the end of the function.
        runCatching { waitFor("The program stops after ${places.last()}", 5.seconds) { suspendedAt().let { it != null && it != places.last() } } }
        places += suspendedAt() ?: error("The program runs away after $places")
      }
      toggleLineBreakpoint(sample.file, inside.line - 1)
      toggleLineBreakpoint(sample.file, stop.line - 1)
      clickDebugButton("Resume Program")
      waitForStop(stop)
    }
    check("a removed breakpoint does not stop the program") {
      toggleLineBreakpoint(sample.file, stop.line - 1)
      clickDebugButton("Resume Program")
      waitFor("The program runs", 10.seconds) { suspendedAt() == null }
      Thread.sleep(3000)
      expect(null, suspendedAt(), "The stop without a breakpoint")
    }
    check("stop ends the program") {
      clickDebugButton("Stop")
      waitFor("The session ends", 30.seconds) { debugSession()?.isStopped() != false }
    }
    check("run shows the output") {
      start("Run")
      waitFor("The console has the output", 2.minutes, getter = { consoleText() }, checker = { "round 2" in it })
      clickDebugButton("Stop")
    }
    paintWindows("debug-${sample.name}")
  }
}

/** A program that repeats a round each 300 ms. */
class DebugSample(
  val name: String,
  val files: Map<String, String>,
  val file: String,
  /** The line with the run icon, in [startFile]. */
  val start: String,
  /** The line of the breakpoint. The next line is a statement too. */
  val breakpoint: String,
  /** A variable and its value in the first round. */
  val variable: String,
  val startFile: String = file,
  /** False when the debugger reads a new breakpoint only while the program stands (Xdebug). */
  val breakpointsWhileRunning: Boolean = true,
  /** The last statement of the function that [breakpoint] calls. Only the test of the steps needs it. */
  val inFunction: String = "",
)

object DebugSamples {
  val go = DebugSample(
    name = "go",
    files = mapOf(
      "go.mod" to "module example.com/rounds\n\ngo 1.24",
      "main.go" to """
package main

import (
	"fmt"
	"time"
)

func describe(round int, answer int) string {
	return fmt.Sprintf("round %d of %d", round, answer)
}

func main() {
	answer := 42
	for round := 1; round < 1000; round++ {
		text := describe(round, answer)
		fmt.Println(text)
		time.Sleep(300 * time.Millisecond)
	}
}
""",
    ),
    file = "main.go",
    start = "func main()",
    breakpoint = "text := describe",
    inFunction = "return fmt.Sprintf",
    variable = "answer = 42",
  )

  val csharp = DebugSample(
    name = "csharp",
    files = mapOf(
      "Rounds.csproj" to """
<Project Sdk="Microsoft.NET.Sdk">
  <PropertyGroup>
    <OutputType>Exe</OutputType>
    <TargetFramework>net10.0</TargetFramework>
    <Nullable>enable</Nullable>
    <ImplicitUsings>enable</ImplicitUsings>
  </PropertyGroup>
</Project>
""",
      // The code between the function and its caller is not the code of the user, as in a library.
      "Program.cs" to """
using System.Diagnostics;
namespace Rounds;

[DebuggerNonUserCode]
public static class Mediator
{
    public static async ValueTask<string> Send(Func<int, int, Task<string>> handler, int round, int answer)
    {
        return await handler(round, answer).ConfigureAwait(false);
    }
}

public static class Program
{
    private static async Task<string> Describe(int round, int answer)
    {
        await Task.Delay(1);
        return "round " + round + " of " + answer;
    }

    public static async Task Main()
    {
        var answer = 42;
        for (var round = 1; round < 1000; round++)
        {
            var text = await Mediator.Send(Describe, round, answer);
            Console.WriteLine(text);
            Thread.Sleep(300);
        }
    }
}
""",
    ),
    file = "Program.cs",
    start = "public static async Task Main()",
    breakpoint = "var text = ",
    inFunction = "return \"round ",
    variable = "answer = 42",
  )

  val php = DebugSample(
    name = "php",
    files = mapOf(
      "composer.json" to """{"name": "example/rounds"}""",
      "rounds.php" to """
<?php

function describe(int ${'$'}round, int ${'$'}answer): string
{
    return "round ${'$'}round of ${'$'}answer";
}

${'$'}answer = 42;
for (${'$'}round = 1; ${'$'}round < 1000; ${'$'}round++) {
    ${'$'}text = describe(${'$'}round, ${'$'}answer);
    echo ${'$'}text, "\n";
    usleep(300000);
}
""",
    ),
    file = "rounds.php",
    start = "<?php",
    breakpoint = "\$text = ",
    inFunction = "return \"round ",
    variable = "\$answer = 42",
    breakpointsWhileRunning = false,
  )

  val typescript = DebugSample(
    name = "typescript",
    files = mapOf(
      "package.json" to """
{
  "name": "rounds",
  "private": true,
  "type": "module",
  "scripts": {
    "start": "node src/main.ts"
  }
}
""",
      "tsconfig.json" to """{"compilerOptions": {"target": "ES2022", "module": "ESNext", "moduleResolution": "bundler", "strict": true}, "include": ["src"]}""",
      "src/main.ts" to """
async function describe(round: number, answer: number): Promise<string> {
  await new Promise(resolve => setTimeout(resolve, 1))
  return `round ${'$'}{round} of ${'$'}{answer}`
}

const answer: number = 42
for (let round = 1; round < 1000; round++) {
  const text = await describe(round, answer)
  console.log(text)
  await new Promise(resolve => setTimeout(resolve, 300))
}
""",
    ),
    file = "src/main.ts",
    start = "\"start\"",
    breakpoint = "const text = ",
    inFunction = "return `round",
    variable = "answer = 42",
    startFile = "package.json",
  )
}
