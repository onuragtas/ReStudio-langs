package dev.restudio.dotnet

import com.google.gson.JsonParser
import com.intellij.execution.Location
import com.intellij.execution.PsiLocation
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.PlatformCoreDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.dotnet.lsp.DotnetTestRunCommandAction
import dev.restudio.dotnet.lsp.DotnetTestRunCommandAction.TestRunRequest
import dev.restudio.dotnet.lsp.NestedCodeAction
import dev.restudio.dotnet.lsp.RoslynNestedCodeActionCommandAction
import dev.restudio.dotnet.lsp.RoslynPeekReferencesCommandAction
import dev.restudio.dotnet.run.DotnetRunConfiguration
import dev.restudio.dotnet.test.DotnetTestRunConfiguration
import java.nio.file.Path

class RoslynCommandTest : BasePlatformTestCase() {
  private val productTests = Path.of("../testdata/dotnet/tests/Shop.Domain.Tests/ProductTests.cs").toAbsolutePath().normalize()

  /** The argument of the "Run Test" code lens, as the LSP probe recorded it (case roslyn-codelens). */
  private fun argument(line: Int, debug: Boolean) = JsonParser.parseString(
    """{"textDocument":{"uri":"${productTests.toUri()}"},"range":{"start":{"line":$line,"character":16},"end":{"line":$line,"character":39}},"attachDebugger":$debug,"runSettingsPath":null}"""
  ).asJsonObject

  fun `test the code lens commands have actions`() {
    assertTrue(ActionManager.getInstance().getAction("dotnet.test.run") is DotnetTestRunCommandAction)
    assertTrue(ActionManager.getInstance().getAction("roslyn.client.peekReferences") is RoslynPeekReferencesCommandAction)
    assertTrue(ActionManager.getInstance().getAction("roslyn.client.nestedCodeAction") is RoslynNestedCodeActionCommandAction)
  }

  /** The shape of the argument of "Suppress or configure issues" (LSP probe, case roslyn-closed-default). */
  fun `test the suppress choices of a nested code action without the Fix All choices`() {
    val uri = productTests.toUri()
    fun nested(title: String, path: List<String>, fixAll: Boolean = false): String {
      val data = """{"UniqueIdentifier":"$title","CustomTags":[],"TextDocument":{"uri":"$uri"},"CodeActionPath":[${path.joinToString { "\"$it\"" }}]}"""
      val command = if (fixAll) ""","command":{"title":"$title","command":"roslyn.client.fixAllCodeAction","arguments":[$data]}""" else ""
      return """{"title":"$title","kind":"quickfix"$command,"data":$data}"""
    }
    val root = "Suppress or configure issues"
    val argument = JsonParser.parseString(
      """{"UniqueIdentifier":"$root","CustomTags":[],"TextDocument":{"uri":"$uri"},"CodeActionPath":["$root"],"NestedCodeActions":[""" +
      listOf(
        nested("In Source", listOf(root, "Suppress CS0219", "In Source")),
        nested("Fix All: In Source", listOf(root, "Suppress CS0219", "In Source"), fixAll = true),
        nested("Warning", listOf(root, "Configure CS0219 severity", "Warning")),
      ).joinToString(",") + "]}"
    ).asJsonObject
    val choices = NestedCodeAction.parse(argument)
    assertEquals(listOf("Suppress CS0219 › In Source", "Configure CS0219 severity › Warning"), choices.map { it.label })
    assertEquals("In Source", choices.first().action.title)
    assertNull(choices.first().action.edit)
    // codeAction/resolve needs the data of the nested action.
    assertTrue(choices.first().action.data.toString().contains("Suppress CS0219"))
  }

  fun `test Run Test on a method line runs that test`() {
    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(productTests)
    val request = TestRunRequest.parse(argument(line = 7, debug = true))!!
    assertTrue(request.debug)
    val configuration = request.configuration(project)!!.configuration as DotnetTestRunConfiguration
    assertEquals("FullyQualifiedName=Shop.Domain.Tests.ProductTests.PriceWithTaxAddsTheRate", configuration.testFilter)
  }

  fun `test Run All Tests on a class line runs the classes of the file`() {
    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(productTests)
    val request = TestRunRequest.parse(argument(line = 4, debug = false))!!
    val configuration = request.configuration(project)!!.configuration as DotnetTestRunConfiguration
    assertEquals("FullyQualifiedName~Shop.Domain.Tests.ProductTests.", configuration.testFilter)
  }

  fun `test a worker program runs from the project view`() {
    myFixture.addFileToProject("Svc/Svc.csproj", "<Project Sdk=\"Microsoft.NET.Sdk.Worker\"><PropertyGroup><TargetFramework>net10.0</TargetFramework></PropertyGroup></Project>")
    val program = myFixture.addFileToProject("Svc/Program.cs", "using Svc;\n\nvar builder = Host.CreateApplicationBuilder(args);\nbuilder.Build().Run();\n")
    // The project view gives the file and no editor.
    val dataContext = SimpleDataContext.builder()
      .add(CommonDataKeys.PROJECT, project)
      .add(PlatformCoreDataKeys.MODULE, myFixture.module)
      .add(CommonDataKeys.PSI_ELEMENT, program)
      .add(Location.DATA_KEY, PsiLocation(program))
      .build()
    val configurations = ConfigurationContext.getFromContext(dataContext, "test").configurationsFromContext.orEmpty().map { it.configuration }
    assertEquals(".NET: Svc", (configurations.single() as DotnetRunConfiguration).name)
  }
}
