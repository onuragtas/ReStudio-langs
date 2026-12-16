package dev.restudio.core.dap

import org.eclipse.lsp4j.debug.EvaluateArguments
import org.eclipse.lsp4j.debug.EvaluateArgumentsContext
import org.eclipse.lsp4j.debug.Scope
import org.eclipse.lsp4j.debug.ScopesArguments
import org.eclipse.lsp4j.debug.ScopesResponse
import org.eclipse.lsp4j.debug.Variable
import org.eclipse.lsp4j.debug.VariablesArguments
import org.eclipse.lsp4j.debug.VariablesResponse
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletableFuture.completedFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * Gives the present values of the variables of a frame.
 *
 * V8 copies the variables when the program stops. So js-debug shows the old values after the user changes a variable. After a
 * change, this evaluates the name of each variable and puts the result in the answer of the adapter.
 */
internal class FreshVariables(private val server: IDebugProtocolServer) {
  private class Place(val frameId: Int, val scope: Scope, val inner: List<Scope>)

  private val places = ConcurrentHashMap<Int, Place>()

  @Volatile
  private var changed = false

  /** The same server, with the present values in the answer to `variables`. */
  val proxy: IDebugProtocolServer = Proxy.newProxyInstance(javaClass.classLoader, server.javaClass.interfaces) { _, method, arguments ->
    val argument = arguments?.singleOrNull()
    when {
      method.name == "scopes" && argument is ScopesArguments -> scopes(argument)
      method.name == "variables" && argument is VariablesArguments -> variables(argument)
      else -> try {
        method.invoke(server, *arguments.orEmpty())
      }
      catch (e: InvocationTargetException) {
        throw e.targetException
      }
    }
  } as IDebugProtocolServer

  /** The user evaluated an expression or changed a value. Each expression can change the variables. */
  fun changed() {
    changed = true
  }

  fun stopped() {
    changed = false
    places.clear()
  }

  private fun scopes(arguments: ScopesArguments): CompletableFuture<ScopesResponse> = server.scopes(arguments).thenApply { response ->
    // There are hundreds of global names. The flag "expensive" does not help, because js-debug also sets it for a module.
    val scopes = response.scopes.orEmpty().filter { !it.name.startsWith("Global") }
    scopes.forEachIndexed { i, scope -> places[scope.variablesReference] = Place(arguments.frameId, scope, scopes.take(i)) }
    response
  }

  private fun variables(arguments: VariablesArguments): CompletableFuture<VariablesResponse> {
    val response = server.variables(arguments)
    val place = places[arguments.variablesReference]
    if (!changed || place == null) return response
    // The frame sees only the inner one of two variables with the same name.
    val hidden = place.inner.fold(completedFuture(emptySet<String>())) { names, scope ->
      names.thenCombine(server.variables(VariablesArguments().apply { variablesReference = scope.variablesReference })) { known, inner ->
        known + inner.variables.map { it.name }
      }
    }
    return response.thenCombine(hidden) { current, names -> current to names }.thenCompose { (current, names) ->
      val parts = current.variables.map { if (it.name in names || !NAME.matches(it.name)) completedFuture(it) else present(it, place.frameId) }
      CompletableFuture.allOf(*parts.toTypedArray()).thenApply { current.apply { variables = parts.map { it.join() }.toTypedArray() } }
    }
  }

  private fun present(variable: Variable, frame: Int): CompletableFuture<Variable> =
    server.evaluate(EvaluateArguments().apply {
      expression = variable.name
      frameId = frame
      context = EvaluateArgumentsContext.WATCH
    }).handle { answer, _ ->
      // A variable before its declaration has no value, and the evaluation fails.
      if (answer != null) variable.apply {
        value = answer.result
        type = answer.type
        variablesReference = answer.variablesReference
        namedVariables = answer.namedVariables
        indexedVariables = answer.indexedVariables
      }
      variable
    }

  private companion object {
    val NAME = Regex("""(?!this$)[$\p{L}_][$\p{L}\p{N}_]*""")
  }
}
