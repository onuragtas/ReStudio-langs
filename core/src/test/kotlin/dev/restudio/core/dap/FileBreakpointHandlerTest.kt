package dev.restudio.core.dap

import com.intellij.execution.configurations.RunConfigurationOptions
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebugSessionListener
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.redhat.devtools.lsp4ij.dap.breakpoints.DAPBreakpointHandler
import com.redhat.devtools.lsp4ij.dap.breakpoints.DAPBreakpointProperties
import com.redhat.devtools.lsp4ij.dap.breakpoints.DAPBreakpointType
import com.redhat.devtools.lsp4ij.dap.definitions.userdefined.UserDefinedDebugAdapterServerDefinition
import org.eclipse.lsp4j.debug.Capabilities
import org.eclipse.lsp4j.debug.ExceptionBreakpointsFilter
import org.eclipse.lsp4j.debug.SetBreakpointsArguments
import org.eclipse.lsp4j.debug.SetBreakpointsResponse
import org.eclipse.lsp4j.debug.SetExceptionBreakpointsArguments
import org.eclipse.lsp4j.debug.SetExceptionBreakpointsResponse
import org.eclipse.lsp4j.debug.Source
import org.eclipse.lsp4j.debug.StackFrame
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.CompletableFuture

/** The state of the breakpoints in the debug adapter after the user mutes or removes them. */
class FileBreakpointHandlerTest : BasePlatformTestCase() {
  /** The lines of each file that the adapter has, as the last `setBreakpoints` request of the file says. */
  private val lines = HashMap<String, List<Int>>()
  private var exceptionFilters: List<String>? = null
  private var muted = false
  private val directory by lazy { FileUtil.createTempDirectory("breakpoints", null).toPath().toRealPath() }
  private val listeners = ArrayList<XDebugSessionListener>()

  private val server = proxy<IDebugProtocolServer> { name, arguments ->
    when (name) {
      "setBreakpoints" -> {
        val request = arguments[0] as SetBreakpointsArguments
        lines[request.source.name] = request.breakpoints.map { it.line }
        CompletableFuture.completedFuture(SetBreakpointsResponse().apply { breakpoints = emptyArray() })
      }
      "setExceptionBreakpoints" -> {
        exceptionFilters = (arguments[0] as SetExceptionBreakpointsArguments).filters.toList()
        CompletableFuture.completedFuture(SetExceptionBreakpointsResponse())
      }
      else -> error(name)
    }
  }
  private val session = proxy<XDebugSession> { name, arguments ->
    when (name) {
      "areBreakpointsMuted" -> muted
      "addSessionListener" -> listeners.add(arguments[0] as XDebugSessionListener)
      else -> null
    }
  }

  private inline fun <reified T> proxy(crossinline answer: (String, Array<Any?>) -> Any?): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { self, method, arguments ->
      when (method.name) {
        "equals" -> self === arguments[0]
        "hashCode" -> System.identityHashCode(self)
        "toString" -> T::class.java.simpleName
        else -> answer(method.name, arguments ?: emptyArray()).takeIf { method.returnType != Void.TYPE }
      }
    } as T

  /** The handler of a language plugin: its adapter factory makes the descriptor, and the descriptor makes the handler. */
  private fun handler(): DAPBreakpointHandler {
    val factory = object : FileDebugAdapterFactory(setOf("txt")) {}
    factory.setServerDefinition(UserDefinedDebugAdapterServerDefinition("test", "test", "", emptyList(), emptyList()))
    return factory.createDebugAdapterDescriptor(RunConfigurationOptions(), ExecutionEnvironment())
      .createBreakpointHandler(session, project) as DAPBreakpointHandler
  }

  /** A file on the disk. The adapter needs a real path. */
  private fun localFile(name: String): VirtualFile {
    val path = directory.resolve(name)
    Files.writeString(path, "1\n2\n3\n")
    return LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)!!
  }

  private fun breakpoint(file: VirtualFile, line: Int): XLineBreakpoint<DAPBreakpointProperties> {
    val type = XBreakpointType.EXTENSION_POINT_NAME.findExtensionOrFail(DAPBreakpointType::class.java)
    val manager = XDebuggerManager.getInstance(project).breakpointManager
    val breakpoint = runWriteAction { manager.addLineBreakpoint(type, file.url, line, DAPBreakpointProperties()) }
    Disposer.register(testRootDisposable) { runWriteAction { manager.removeBreakpoint(breakpoint) } }
    return breakpoint
  }

  fun `test mute removes the breakpoints of all files`() {
    val a = localFile("a.txt")
    val b = localFile("b.txt")
    val breakpoints = listOf(breakpoint(a, 0), breakpoint(a, 2), breakpoint(b, 1))
    val handler = handler()
    breakpoints.forEach(handler::registerBreakpoint)
    handler.initialize(server, Capabilities())
    assertEquals(mapOf("a.txt" to listOf(1, 3), "b.txt" to listOf(2)), lines)

    // The platform mutes a session with these calls.
    breakpoints.forEach { handler.unregisterBreakpoint(it, true) }
    assertEquals(mapOf("a.txt" to emptyList<Int>(), "b.txt" to emptyList<Int>()), lines)

    breakpoints.forEach(handler::registerBreakpoint)
    assertEquals(mapOf("a.txt" to listOf(1, 3), "b.txt" to listOf(2)), lines)

    // One removed breakpoint, while the same file and another file have more.
    handler.unregisterBreakpoint(breakpoints[0], false)
    assertEquals(mapOf("a.txt" to listOf(3), "b.txt" to listOf(2)), lines)
    handler.unregisterBreakpoint(breakpoints[1], false)
    assertEquals(mapOf("a.txt" to emptyList(), "b.txt" to listOf(2)), lines)
  }

  fun `test run to cursor keeps its breakpoint until the program stops`() {
    val a = localFile("a.txt")
    val first = breakpoint(a, 0)
    val handler = handler() as FileBreakpointHandler
    handler.initialize(server, Capabilities())
    handler.registerBreakpoint(first)
    handler.registerTemporaryBreakpoint(XDebuggerUtil.getInstance().createPosition(a, 2)!!).join()
    assertEquals(mapOf("a.txt" to listOf(1, 3)), lines)
    // The user adds a breakpoint while the program runs.
    val second = breakpoint(a, 1)
    handler.registerBreakpoint(second)
    assertEquals(mapOf("a.txt" to listOf(1, 2, 3)), lines)

    fun frame(number: Int) = StackFrame().apply { line = number; source = Source().apply { path = a.path } }
    // A breakpoint that only logs does not end the run.
    assertFalse(handler.isCursor(frame(1)))
    assertEquals(mapOf("a.txt" to listOf(1, 2, 3)), lines)
    assertTrue(handler.isCursor(frame(3)))
    handler.stopped()
    assertEquals(mapOf("a.txt" to listOf(1, 2)), lines)
    assertFalse(handler.isCursor(frame(3)))

    handler.registerTemporaryBreakpoint(XDebuggerUtil.getInstance().createPosition(a, 2)!!).join()
    // An other breakpoint stopped the program first.
    handler.stopped()
    assertEquals(mapOf("a.txt" to listOf(1, 2)), lines)
  }

  fun `test mute turns off the exception breakpoints`() {
    val handler = handler()
    handler.initialize(server, Capabilities())
    fun mute(value: Boolean) {
      muted = value
      listeners.forEach { it.breakpointsMuted(value) }
    }
    mute(true)
    assertNull("An adapter without filters gets no request", exceptionFilters)
    // The session starts with muted breakpoints.
    val filter = ExceptionBreakpointsFilter().apply { filter = "uncaught"; label = "Uncaught"; default_ = true }
    handler.sendExceptionBreakpointFilters(arrayOf(filter), server)
    assertEquals(emptyList<String>(), exceptionFilters)
    mute(false)
    assertEquals(listOf("uncaught"), exceptionFilters)
    mute(true)
    assertEquals(emptyList<String>(), exceptionFilters)
  }
}
