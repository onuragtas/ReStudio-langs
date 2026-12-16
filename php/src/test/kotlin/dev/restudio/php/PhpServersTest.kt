package dev.restudio.php

import com.intellij.openapi.util.JDOMUtil
import com.intellij.util.xmlb.XmlSerializer
import dev.restudio.php.debug.PathMapping
import dev.restudio.php.debug.PhpDebugSettings
import dev.restudio.php.debug.PhpServer
import dev.restudio.php.debug.PhpServerList
import dev.restudio.php.debug.PhpServerMatch
import dev.restudio.php.debug.XdebugConnection
import dev.restudio.php.debug.XdebugRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class PhpServersTest {
  private val api = server("api", "shop.test", 8080, "/work/shop" to "/var/www/html")
  private val admin = server("admin", "shop.test", 8090, "/work/shop/admin" to "/srv/admin")
  private val servers = listOf(api, admin)

  private fun server(name: String, host: String, port: Int, vararg mappings: Pair<String, String>) =
    PhpServer(name, host, port, true, false, mappings.map { PathMapping(it.first, it.second) }.toMutableList())

  private fun find(request: XdebugRequest, vararg files: String) = PhpServerMatch.find(servers, request) { it in files }

  @Test
  fun `the name of PHP_IDE_CONFIG selects the server`() {
    assertEquals(admin, find(XdebugRequest("/x.php", configuredServer = "admin", serverName = "shop.test", serverPort = 8080)))
    assertNull(find(XdebugRequest("/x.php", configuredServer = "other", serverName = "shop.test", serverPort = 8080)))
  }

  @Test
  fun `the host and the port select the server`() {
    assertEquals(admin, find(XdebugRequest("/x.php", serverName = "shop.test", serverPort = 8090)))
    // In a container, nginx has the port 80 and the browser an other one.
    assertEquals(admin, find(XdebugRequest("/x.php", serverName = "_", serverPort = 80, host = "shop.test:8090")))
    assertEquals(api, find(XdebugRequest("/x.php", serverName = "SHOP.test", serverPort = 443)))
    assertNull(find(XdebugRequest("/x.php", serverName = "blog.test", serverPort = 8080)))
  }

  @Test
  fun `a command line script selects the server whose mapping has it`() {
    assertEquals(api, find(XdebugRequest("/var/www/html/bin/console"), "/work/shop/bin/console"))
    assertNull(find(XdebugRequest("/var/www/html/bin/console")))
  }

  @Test
  fun `the longest mapping gives the local path`() {
    val server = server("s", "h", 80, "/work" to "/var/www", "/lib/core" to "/var/www/vendor/core/")
    assertEquals("/lib/core/a.php", server.toLocal("/var/www/vendor/core/a.php"))
    assertEquals("/work/a.php", server.toLocal("/var/www/a.php"))
    assertNull(server.toLocal("/var/www2/a.php"))
    assertNull(server.copyOf().apply { useMappings = false }.toLocal("/var/www/a.php"))
  }

  @Test
  fun `a new server gets the mapping with the longest common end`() {
    val files = setOf("/work/shop/public/index.php", "/work/shop/index.php")
    assertEquals(PathMapping("/work/shop", "/var/www/html"), PhpServerMatch.propose("/work/shop", "/var/www/html/public/index.php", files::contains))
    assertNull(PhpServerMatch.propose("/work/shop", "/var/www/html/other.php", files::contains))
  }

  @Test
  fun `the ports of the settings`() {
    assertEquals(listOf(10000, 55656), PhpDebugSettings.parsePorts("10000, 55656,10000"))
    for (text in listOf("", "9003,", "abc", "0", "70000")) assertNull(text, PhpDebugSettings.parsePorts(text))
  }

  @Test
  fun `the settings file keeps the servers`() {
    val list = PhpServerList(mutableListOf(api.copyOf().apply { shared = true }))
    val xml = JDOMUtil.write(XmlSerializer.serialize(list))
    assertEquals(list.servers, XmlSerializer.deserialize(JDOMUtil.load(xml), PhpServerList::class.java).servers)
  }

  /** Plays Xdebug and the debug adapter. */
  @Test
  fun `the connection asks for the server and goes to the adapter`() {
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { ide ->
      ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { adapter ->
        val commands = CompletableFuture.supplyAsync {
          Socket(ide.inetAddress, ide.localPort).use { xdebug ->
            val input = DataInputStream(xdebug.getInputStream())
            xdebug.send("""<?xml version="1.0"?><init fileuri="file:///var/www/html/a%20b.php" language="PHP"/>""")
            val question = input.command()
            val answer = Base64.getEncoder().encodeToString("serverName=api\nshop.test\n80\nshop.test:8080".toByteArray())
            xdebug.send("""<?xml version="1.0"?><response command="eval"><property type="string" encoding="base64"><![CDATA[$answer]]></property></response>""")
            listOf(question, input.command(), input.command(), input.command())
          }
        }
        val greeting = CompletableFuture.supplyAsync {
          adapter.accept().use { socket ->
            val input = DataInputStream(socket.getInputStream())
            val length = input.command().toInt()
            val xml = input.readNBytes(length).decodeToString()
            for (command in listOf("feature_set -i 1 -n max_data -v 5", "run -i 2", "run -i 3")) socket.getOutputStream().write(command.toByteArray() + 0)
            socket.getOutputStream().flush()
            commands.get(10, TimeUnit.SECONDS)
            xml
          }
        }
        val connection = XdebugConnection(ide.accept())
        assertEquals(XdebugRequest("/var/www/html/a b.php", "api", "shop.test", 80, "shop.test:8080"), connection.readRequest())
        connection.relay(Socket(adapter.inetAddress, adapter.localPort), stopAtFirstLine = true) { thread(block = it) }
        val sent = commands.get(10, TimeUnit.SECONDS)
        assertTrue(sent[0], sent[0].startsWith("eval -i 1 -- "))
        assertEquals(listOf("feature_set -i 1 -n max_data -v 5", "step_into -i 2", "run -i 3"), sent.drop(1))
        assertTrue(greeting.get(10, TimeUnit.SECONDS).contains("<init "))
      }
    }
  }

  private fun Socket.send(xml: String) {
    getOutputStream().write("${xml.length}".toByteArray() + 0 + xml.toByteArray() + 0)
    getOutputStream().flush()
  }

  private fun DataInputStream.command(): String = buildString {
    while (true) {
      val next = read()
      if (next < 0) throw IOException("closed")
      if (next == 0) return@buildString
      append(next.toChar())
    }
  }
}
