package dev.restudio.core.dap

import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/**
 * Returns a server that gives each request with one argument to [answer] first. When [answer] gives null, this server answers.
 *
 * The result has all interfaces of this server, because LSP4J also needs its `Endpoint`.
 */
internal fun IDebugProtocolServer.intercept(answer: (method: String, argument: Any?) -> Any?): IDebugProtocolServer =
  Proxy.newProxyInstance(IDebugProtocolServer::class.java.classLoader, javaClass.interfaces) { _, method, arguments ->
    arguments?.singleOrNull()?.let { answer(method.name, it) } ?: try {
      method.invoke(this, *arguments.orEmpty())
    }
    catch (e: InvocationTargetException) {
      throw e.targetException
    }
  } as IDebugProtocolServer
