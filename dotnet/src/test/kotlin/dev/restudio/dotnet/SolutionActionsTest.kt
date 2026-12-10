package dev.restudio.dotnet

import com.intellij.execution.RunManager
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.dotnet.run.DotnetRunConfiguration
import dev.restudio.dotnet.run.DotnetRunConfigurationType
import dev.restudio.dotnet.sdk.DotnetSdk
import dev.restudio.dotnet.solution.DotnetAddProjectReferenceAction
import dev.restudio.dotnet.solution.DotnetBuildKind
import dev.restudio.dotnet.solution.DotnetSetStartupProjectAction
import dev.restudio.dotnet.solution.SolutionModel
import dev.restudio.dotnet.solution.SolutionSnapshot
import dev.restudio.dotnet.solution.StartupProject
import dev.restudio.dotnet.solution.isStartupProject
import java.nio.file.Files
import java.nio.file.Path

/** Tests the actions of the project nodes in the Solution view: build, references and the startup project. */
class SolutionActionsTest : BasePlatformTestCase() {
  private val sample = Path.of("../testdata/dotnet").toAbsolutePath().normalize()
  private val solution = sample.resolve("Shop.sln")
  private val worker = sample.resolve("src/Shop.Worker/Shop.Worker.csproj")
  private val api = sample.resolve("src/Shop.Api/Shop.Api.csproj")
  private val cli = sample.resolve("src/Shop.Cli/Shop.Cli.csproj")

  override fun tearDown() {
    try {
      // The light project stays open for the next tests. Remove the state that this test made.
      StartupProject.getInstance(project).loadState(StartupProject.Options())
      val runManager = RunManager.getInstance(project)
      runManager.getConfigurationSettingsList(DotnetRunConfigurationType.getInstance()).forEach(runManager::removeConfiguration)
    }
    finally {
      super.tearDown()
    }
  }

  /** Loads [directory] into the Solution model. Without the dotnet command, the projects are not evaluated. */
  private fun load(directory: Path): SolutionSnapshot {
    val model = SolutionModel.getInstance(project)
    model.useDirectory(directory)
    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(directory)!!.refresh(false, true)
    return model.reloadNow()!!
  }

  fun `test the build, rebuild and clean command lines`() {
    assertEquals(listOf("build", api.toString(), "-nologo"), DotnetBuildKind.BUILD.arguments(api))
    assertEquals(listOf("build", api.toString(), "--no-incremental", "-nologo"), DotnetBuildKind.REBUILD.arguments(api))
    assertEquals(listOf("clean", api.toString(), "-nologo"), DotnetBuildKind.CLEAN.arguments(api))
    val commandLine = DotnetBuildKind.REBUILD.commandLine(Path.of("/usr/bin/dotnet"), api)
    assertEquals("/usr/bin/dotnet", commandLine.exePath)
    assertEquals(api.parent.toFile(), commandLine.workDirectory)
    assertEquals("en", commandLine.environment["DOTNET_CLI_UI_LANGUAGE"])
  }

  fun `test the project reference command lines`() {
    val domain = sample.resolve("src/Shop.Domain/Shop.Domain.csproj")
    val application = sample.resolve("src/Shop.Application/Shop.Application.csproj")
    assertEquals(
      listOf(
        listOf("add", cli.toString(), "reference", domain.toString()),
        listOf("remove", cli.toString(), "reference", application.toString()),
      ),
      DotnetAddProjectReferenceAction.referenceCommands(cli, listOf(domain), listOf(application)),
    )
    assertEquals(listOf(listOf("add", cli.toString(), "reference", domain.toString(), api.toString())),
                 DotnetAddProjectReferenceAction.referenceCommands(cli, listOf(domain, api), emptyList()))
    assertEmpty(DotnetAddProjectReferenceAction.referenceCommands(cli, emptyList(), emptyList()))
  }

  fun `test the reference candidates of the sample do not make a cycle`() {
    if (DotnetSdk.command() == null) return
    val snapshot = load(sample)
    val application = sample.resolve("src/Shop.Application/Shop.Application.csproj")
    // Api, Infrastructure, Cli, Worker and Api.Tests reference Shop.Application, directly or through other projects.
    assertEquals(listOf("Shop.Domain", "Shop.Domain.Tests"), DotnetAddProjectReferenceAction.referenceCandidates(snapshot, application).map { it.name })
  }

  fun `test the startup project is kept for each solution`() {
    load(sample)
    val startup = StartupProject.getInstance(project)
    assertNull(startup.current())
    startup.setCurrent(worker)
    assertEquals(worker, startup.current())
    assertEquals(worker, startup.get(solution))
    assertTrue(isStartupProject(project, worker))
    assertFalse(isStartupProject(project, api))
    // The state is in the workspace file, with the solution file as the key.
    assertEquals(mapOf(solution.toString() to worker.toString()), startup.state.projects)
    // A project that is not in the solution is not the startup project.
    startup.set(solution, sample.resolve("Missing/Missing.csproj"))
    assertNull(startup.current())
  }

  fun `test set as startup project selects a run configuration of the project`() {
    load(sample)
    DotnetSetStartupProjectAction.setStartupProject(project, worker)
    val runManager = RunManager.getInstance(project)
    PlatformTestUtil.waitWithEventsDispatching("No run configuration", { runManager.selectedConfiguration != null }, 30)
    val selected = runManager.selectedConfiguration!!.configuration as DotnetRunConfiguration
    assertEquals(worker.toString(), selected.projectFile)
    assertEquals(worker, StartupProject.getInstance(project).current())

    // A second project gets its own configuration. Back to the first project selects the existing configuration again.
    DotnetSetStartupProjectAction.setStartupProject(project, cli)
    PlatformTestUtil.waitWithEventsDispatching("No run configuration", { (runManager.selectedConfiguration?.configuration as? DotnetRunConfiguration)?.projectFile == cli.toString() }, 30)
    DotnetSetStartupProjectAction.setStartupProject(project, worker)
    assertEquals(worker.toString(), (runManager.selectedConfiguration!!.configuration as DotnetRunConfiguration).projectFile)
    assertEquals(2, runManager.getConfigurationSettingsList(DotnetRunConfigurationType.getInstance()).size)
    assertTrue(isStartupProject(project, worker))
    assertFalse(isStartupProject(project, cli))
  }

  fun `test a new run configuration runs the startup project`() {
    load(sample)
    val factory = DotnetRunConfigurationType.getInstance().configurationFactories.single()
    val empty = RunManager.getInstance(project).createConfiguration("", factory).configuration as DotnetRunConfiguration
    empty.onNewConfigurationCreated()
    assertEquals("", empty.projectFile)

    StartupProject.getInstance(project).setCurrent(worker)
    val configuration = RunManager.getInstance(project).createConfiguration("", factory).configuration as DotnetRunConfiguration
    configuration.onNewConfigurationCreated()
    assertEquals(worker.toString(), configuration.projectFile)
    assertEquals(worker.parent.toString(), configuration.workingDirectory)
  }

  fun `test add and remove a project reference with dotnet`() {
    if (DotnetSdk.command() == null) return
    val root = Files.createTempDirectory("solution-reference").toRealPath()
    VfsRootAccess.allowRootAccess(testRootDisposable, root.toString())
    val app = library(root, "App")
    val lib = library(root, "Lib")
    load(root)

    assertTrue(DotnetAddProjectReferenceAction.changeReferences(project, app, DotnetAddProjectReferenceAction.referenceCommands(app, listOf(lib), emptyList())))
    assertTrue(Files.readString(app).contains("<ProjectReference Include=\"..\\Lib\\Lib.csproj\" />"))
    assertEquals(listOf(lib), load(root).projects[app]!!.msbuild!!.projectReferences)
    // Lib cannot reference App now: that makes a cycle.
    assertEmpty(DotnetAddProjectReferenceAction.referenceCandidates(load(root), lib))

    assertTrue(DotnetAddProjectReferenceAction.changeReferences(project, app, DotnetAddProjectReferenceAction.referenceCommands(app, emptyList(), listOf(lib))))
    assertFalse(Files.readString(app).contains("ProjectReference"))
    assertEmpty(load(root).projects[app]!!.msbuild!!.projectReferences)
  }

  fun `test build and clean a project with dotnet`() {
    val dotnet = DotnetSdk.command() ?: return
    val root = Files.createTempDirectory("solution-build").toRealPath()
    val lib = library(root, "Lib")
    Files.writeString(lib.resolveSibling("Calc.cs"), "namespace Lib;\n\npublic static class Calc\n{\n    public static int Add(int a, int b) => a + b;\n}\n")
    val output = lib.resolveSibling("bin/Debug/net10.0/Lib.dll")

    val build = CapturingProcessHandler(DotnetBuildKind.BUILD.commandLine(dotnet, lib)).runProcess(300_000)
    assertEquals(build.stdout + build.stderr, 0, build.exitCode)
    assertTrue(Files.isRegularFile(output))

    val rebuild = CapturingProcessHandler(DotnetBuildKind.REBUILD.commandLine(dotnet, lib)).runProcess(300_000)
    assertEquals(rebuild.stdout + rebuild.stderr, 0, rebuild.exitCode)

    val clean = CapturingProcessHandler(DotnetBuildKind.CLEAN.commandLine(dotnet, lib)).runProcess(300_000)
    assertEquals(clean.stdout + clean.stderr, 0, clean.exitCode)
    assertFalse(Files.exists(output))
  }

  private fun library(root: Path, name: String): Path {
    val directory = Files.createDirectories(root.resolve(name))
    return Files.writeString(directory.resolve("$name.csproj"), """
      <Project Sdk="Microsoft.NET.Sdk">
        <PropertyGroup>
          <TargetFramework>net10.0</TargetFramework>
        </PropertyGroup>
      </Project>
    """.trimIndent())
  }
}
