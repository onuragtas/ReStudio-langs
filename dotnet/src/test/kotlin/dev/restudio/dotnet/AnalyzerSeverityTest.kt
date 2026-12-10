package dev.restudio.dotnet

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import dev.restudio.dotnet.sdk.DotnetSdk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

/**
 * The sample `tests/Shop.Domain.Tests` has the NuGet analyzers of xunit and an `.editorconfig` that changes three
 * severities (see `AnalyzerSamples.cs`).
 *
 * Roslyn LS applies the same severities in the editor: xUnit2004 is information (3), xUnit2003 is not shown, and CA1822
 * is a warning (2) (LSP probe, case roslyn-analyzers). The client sets no analyzer setting, so the project files
 * control the diagnostics. This test makes sure that the build also sees the severities of the sample.
 */
class AnalyzerSeverityTest {
  private val project = Path.of("../testdata/dotnet/tests/Shop.Domain.Tests").toAbsolutePath().normalize()

  @Test
  fun `the build applies the severities of the editorconfig to the NuGet and SDK analyzers`() {
    val dotnet = DotnetSdk.command() ?: return
    val commandLine = GeneralCommandLine(dotnet.toString(), "build", project.toString(), "--no-incremental", "-nologo")
      .withEnvironment(DotnetSdk.environment())
      .withWorkingDirectory(project)
    val output = CapturingProcessHandler(commandLine).runProcess(300_000)
    assertTrue(output.stdout, output.exitCode == 0)
    assertTrue(output.stdout, output.stdout.contains("AnalyzerSamples.cs(22,16): warning CA1822"))
    // A suggestion and a disabled rule are not in the build output.
    assertFalse(output.stdout, output.stdout.contains("xUnit2003"))
    assertFalse(output.stdout, output.stdout.contains("xUnit2004"))
  }
}
