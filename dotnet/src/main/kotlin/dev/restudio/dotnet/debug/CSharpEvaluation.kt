package dev.restudio.dotnet.debug

import com.intellij.openapi.diagnostic.logger
import com.intellij.util.concurrency.AppExecutorUtil
import com.redhat.devtools.lsp4ij.dap.client.DAPStackFrame
import dev.restudio.core.dap.ExpressionClient
import dev.restudio.core.dap.ExpressionClient.Companion.recover
import dev.restudio.core.dap.ExpressionEvaluation
import dev.restudio.dotnet.DotnetBundle
import org.eclipse.lsp4j.debug.EvaluateResponse
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletableFuture.completedFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * Evaluates the C# expressions that netcoredbg cannot: a class of a `using`, a lambda, LINQ, `out var`, `text.Length`.
 *
 * [CSharpCompiler] makes a library with the expression. The debugged program loads it with `Assembly.LoadFrom`, and
 * netcoredbg then calls its method with the locals. The method gets copies, so this gives a changed local its new value after
 * the call.
 */
class CSharpEvaluation : ExpressionEvaluation {
  private data class Key(val expression: String, val file: String, val line: Int, val types: Map<String, CSharpCompiler.Value>)

  /** A watch runs again at each stop. The program cannot unload a library, so it loads one only for a new expression. */
  private val loaded = ConcurrentHashMap<Key, CSharpCompiler.Answer>()

  override fun retry(client: ExpressionClient, expression: String, frameId: Int?, context: String, error: ResponseErrorException): CompletableFuture<EvaluateResponse>? {
    val position = client.currentFrame?.takeIf { it.frameId == frameId }?.let(DAPStackFrame::getSourcePosition) ?: return null
    val file = position.file.takeIf { it.isInLocalFileSystem } ?: return null
    val frame = Frame(client, expression, frameId, context, file.path, position.line + 1)
    return CompletableFuture.supplyAsync({ CSharpCompiler.getInstance().isAvailable() }, AppExecutorUtil.getAppExecutorService()).thenCompose { available ->
      if (available) compile(frame, emptyMap()) else CompletableFuture.failedFuture(error)
    }
  }

  private class Frame(val client: ExpressionClient, val expression: String, val id: Int?, val context: String, val file: String, val line: Int) {
    fun ask(text: String): CompletableFuture<EvaluateResponse> = client.ask(text, id, context)

    fun call(answer: CSharpCompiler.Answer): CompletableFuture<EvaluateResponse> =
      assign(answer.before).thenCompose { ask(answer.call!!) }.thenCompose { result ->
        if (answer.ready == null) completedFuture(result)
        else ask(answer.ready).thenCompose { if (it.result == "true") assign(answer.after) else completedFuture(Unit) }.thenApply { result }
      }

    private fun assign(assignments: List<CSharpCompiler.Assignment>?): CompletableFuture<Unit> =
      assignments.orEmpty().fold(completedFuture(Unit)) { before, assignment ->
        before.thenCompose { if (assignment.has == null) completedFuture(true) else ask(assignment.has).thenApply { it.result == "true" } }.thenCompose { has ->
          client.assign(assignment.target, if (has) assignment.value else "null", id).thenApply { }.recover {
            CompletableFuture.failedFuture(ExpressionClient.error(DotnetBundle.message("evaluate.assign.failed", assignment.target, it.responseError.message)))
          }
        }
      }
  }

  /** The compiler tells which locals it needs. Then this asks netcoredbg for their types, and compiles again. */
  private fun compile(frame: Frame, values: Map<String, CSharpCompiler.Value>): CompletableFuture<EvaluateResponse> {
    val key = Key(frame.expression, frame.file, frame.line, values)
    loaded[key]?.let { return frame.call(it) }
    return CompletableFuture.supplyAsync({
      CSharpCompiler.getInstance().compile(frame.expression, Path.of(frame.file), frame.line, frame.client.modulePaths, values)
    }, AppExecutorUtil.getAppExecutorService()).thenCompose { answer ->
      val needs = answer.needs
      when {
        needs != null && values.isEmpty() -> needs.fold(completedFuture(values)) { known, name ->
          known.thenCompose { before ->
            frame.ask(name).thenApply { before + (name to CSharpCompiler.Value(it.type.orEmpty(), it.result == "null")) }
          }
        }.thenCompose { compile(frame, it) }
        answer.call != null && answer.library != null -> frame.ask("System.Reflection.Assembly.LoadFrom(${literal(answer.library)})").thenCompose {
          loaded[key] = answer
          frame.call(answer)
        }
        else -> {
          LOG.debug("The compiler refused the expression: ${answer.error}")
          CompletableFuture.failedFuture(ExpressionClient.error(answer.error.orEmpty().lineSequence().first()))
        }
      }
    }
  }

  private fun literal(path: String) = "\"" + path.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

  private companion object {
    val LOG = logger<CSharpEvaluation>()
  }
}
