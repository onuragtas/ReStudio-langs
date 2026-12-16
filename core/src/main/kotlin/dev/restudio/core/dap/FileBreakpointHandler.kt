package dev.restudio.core.dap

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebugSessionListener
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.redhat.devtools.lsp4ij.dap.breakpoints.DAPBreakpointHandler
import com.redhat.devtools.lsp4ij.dap.breakpoints.DAPBreakpointProperties
import com.redhat.devtools.lsp4ij.dap.descriptors.DebugAdapterDescriptor
import org.eclipse.lsp4j.debug.ExceptionBreakpointsFilter
import org.eclipse.lsp4j.debug.SetExceptionBreakpointsArguments
import org.eclipse.lsp4j.debug.StackFrame
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import java.util.concurrent.CompletableFuture

/**
 * Sends the breakpoints of a debug session to the debug adapter.
 *
 * A DAP `setBreakpoints` request replaces the breakpoints of one file. LSP4IJ 0.21.0 sends the empty list of a file
 * only when the session has no other breakpoint. Thus the program still stopped in the other files after "Mute
 * Breakpoints", and after the user removed the last breakpoint of a file. This handler always sends the file of the
 * removed breakpoint. It also turns off the exception breakpoints while the breakpoints are muted.
 */
class FileBreakpointHandler(session: XDebugSession, descriptor: DebugAdapterDescriptor, project: Project) :
  DAPBreakpointHandler(session, descriptor, project) {

  init {
    session.addSessionListener(object : XDebugSessionListener {
      override fun breakpointsMuted(muted: Boolean) {
        // An adapter without such a filter possibly does not know the request.
        if (exceptionBreakpointsPanel.applicableFilters.isNotEmpty()) sendExceptionBreakpointFilters()
      }
    })
  }

  /** The place of "Run to Cursor". The breakpoint stays there until the program stops. */
  @Volatile
  private var cursor: TemporaryBreakpoint? = null

  /** [frame] is at the cursor of "Run to Cursor". */
  fun isCursor(frame: StackFrame?): Boolean {
    val position = cursor?.sourcePosition ?: return false
    return frame?.line == position.line + 1 && frame.source?.path?.let { FileUtil.pathsEqual(it, position.file.path) } == true
  }

  /** The user sees a stop of the program. This ends "Run to Cursor", also when the program stopped at an other place. */
  fun stopped() {
    val position = cursor?.sourcePosition ?: return
    cursor = null
    unregisterTemporaryBreakpoint(position)
  }

  /** Each request replaces the breakpoints of a file, so it also needs the one at the cursor. */
  override fun sendBreakpoints(server: IDebugProtocolServer?, temporary: TemporaryBreakpoint?): CompletableFuture<Void?> {
    if (temporary?.add() == true) cursor = temporary
    return super.sendBreakpoints(server, temporary ?: cursor)
  }

  override fun unregisterBreakpoint(breakpoint: XLineBreakpoint<DAPBreakpointProperties>, temporary: Boolean) {
    val position = breakpoint.sourcePosition
    if (position == null || !supportsBreakpoint(breakpoint)) return
    breakpoints.remove(breakpoint)
    // Sends the files of the other breakpoints, and the file of this position also when it has no breakpoint.
    unregisterTemporaryBreakpoint(position)
  }

  override fun sendExceptionBreakpointFilters() {
    if (debugSession.areBreakpointsMuted()) debugProtocolServers.forEach { sendNoExceptionFilter(it) }
    else super.sendExceptionBreakpointFilters()
  }

  override fun sendExceptionBreakpointFilters(filters: Array<ExceptionBreakpointsFilter>, server: IDebugProtocolServer): CompletableFuture<Void> {
    if (!debugSession.areBreakpointsMuted()) return super.sendExceptionBreakpointFilters(filters, server)
    // The panel shows the filters, and it keeps them for the time when the breakpoints are not muted.
    exceptionBreakpointsPanel.refresh(filters)
    return sendNoExceptionFilter(server)
  }

  private fun sendNoExceptionFilter(server: IDebugProtocolServer): CompletableFuture<Void> =
    server.setExceptionBreakpoints(SetExceptionBreakpointsArguments().apply { filters = emptyArray() }).thenAccept { }
}
