package dev.restudio.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.ai.mcp.McpKubernetesTools
import dev.restudio.data.ai.mcp.McpToolError
import java.nio.file.Files

/** The Kubernetes tools of the MCP server against a k3s cluster in Docker. */
class DockerKubernetesTest : BasePlatformTestCase() {
  fun `test the pods and the logs of a k3s cluster`() {
    if (!DockerSupport.enabled) return
    val kubectl = McpKubernetesTools.findKubectl() ?: return
    val name = "restudio-data-k3s"
    val port = DockerSupport.freePort()
    DockerSupport.cleanup(listOf(name)) {
      DockerSupport.docker("run", "-d", "--name", name, "--privileged", "-p", "127.0.0.1:$port:6443",
                           "rancher/k3s:v1.31.4-k3s1", "server", "--disable", "traefik", "--disable", "metrics-server")
      val config = Files.createTempFile("restudio-k3s", ".yaml")
      DockerSupport.retry(120) {
        val text = DockerSupport.docker("exec", name, "cat", "/etc/rancher/k3s/k3s.yaml")
        check("certificate-authority-data" in text)
        Files.writeString(config, text.replace("127.0.0.1:6443", "127.0.0.1:$port"))
      }
      fun kubectl(vararg args: String) = ProcessBuilder(listOf(kubectl, "--kubeconfig", config.toString()) + args).redirectErrorStream(true).start()
        .let { process -> process.inputStream.bufferedReader().readText().also { check(process.waitFor() == 0) { it } } }
      // A pod needs the default service account, which k3s makes a few seconds after the start.
      DockerSupport.retry(180) {
        kubectl("run", "printer", "--image=busybox:1.36", "--restart=Never", "--labels=app=printer", "--",
                "sh", "-c", "for i in $(seq 1 30); do echo \"line \$i order=\$i\"; done; sleep 3600")
      }
      DockerSupport.retry(240) { check("line 30" in kubectl("logs", "printer")) }

      val tools = McpKubernetesTools(kubectl = { kubectl }, enabled = { true }, kubeconfig = config.toString())
      fun call(tool: String, json: String = "{}") = tools.call(tool, JsonParser.parseString(json).asJsonObject).asJsonObject
      assertEquals("default", call("k8s_contexts").get("current").asString)
      val pod = call("k8s_pods", """{"selector":"app=printer"}""").getAsJsonArray("pods").single().asJsonObject
      assertEquals("printer", pod.get("pod").asString)
      assertEquals("Running", pod.get("phase").asString)
      assertEquals("1/1", pod.get("ready").asString)
      assertTrue(call("k8s_pods", """{"all_namespaces":true}""").getAsJsonArray("pods").any { it.asJsonObject.get("namespace").asString == "kube-system" })

      val tail = call("k8s_pod_logs", """{"pod":"printer","tail":5}""")
      assertEquals(5, tail.get("lines").asInt)
      assertTrue(tail.get("log").asString.trimEnd().endsWith("line 30 order=30"))
      val grep = call("k8s_pod_logs", """{"pod":"printer","grep":"ORDER=2","since":"1h"}""")
      assertEquals(11, grep.get("lines").asInt)
      val missing = runCatching { call("k8s_pod_logs", """{"pod":"nothing"}""") }.exceptionOrNull()
      assertTrue(missing.toString(), missing is McpToolError && "not found" in missing.message.orEmpty())
      val off = runCatching { McpKubernetesTools(enabled = { false }).call("k8s_pods", JsonObject()) }.exceptionOrNull()
      assertTrue(off is McpToolError)
      Files.deleteIfExists(config)
    }
  }
}
