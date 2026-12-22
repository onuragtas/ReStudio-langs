package dev.restudio.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.DockerSupport.cleanup
import dev.restudio.data.DockerSupport.docker
import dev.restudio.data.DockerSupport.freePort
import dev.restudio.data.DockerSupport.retry
import dev.restudio.data.ai.mcp.McpKubernetesTools
import dev.restudio.data.ai.mcp.McpToolError
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.k8s.Kube
import dev.restudio.data.k8s.KubeKind
import dev.restudio.data.k8s.KubePortForwards
import dev.restudio.data.k8s.Kubectl
import dev.restudio.data.k8s.KubernetesSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnector
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.WriteGuard
import dev.restudio.data.ui.SourceTab
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files

/**
 * A Kubernetes connection against a k3s cluster in Docker: an nginx deployment and its service, a deployment that
 * writes log lines, a pod that fails, a config map and a secret. The IDE uses a kubeconfig of its own, never the
 * kubeconfig of the user.
 */
class DockerKubernetesSourceTest : BasePlatformTestCase() {
  fun `test a Kubernetes connection with k3s`() {
    if (!DockerSupport.enabled) return
    val name = "restudio-data-k3s-source"
    val port = freePort()
    cleanup(listOf(name)) {
      docker("run", "-d", "--privileged", "--name", name, "-p", "127.0.0.1:$port:6443", "rancher/k3s:v1.31.4-k3s1", "server", "--disable", "traefik")
      val kubeconfig = Files.createTempFile("restudio-k3s", ".yaml").toFile().apply { deleteOnExit() }
      retry(120) {
        val text = docker("exec", name, "cat", "/etc/rancher/k3s/k3s.yaml")
        check("server:" in text)
        kubeconfig.writeText(text.replace("https://127.0.0.1:6443", "https://127.0.0.1:$port"))
      }
      val kubectl = Kubectl(kubeconfig.path, "")
      retry(180) { check(" Ready " in kubectl.run(listOf("get", "nodes")) + " ") }
      kubectl.run(listOf("create", "namespace", "shop"))
      // A pod needs the default service account, which comes a moment after the namespace.
      retry(60) { kubectl.run(listOf("get", "serviceaccount", "default", "-n", "shop")) }
      kubectl.run(listOf("-n", "shop", "create", "deployment", "web", "--image=nginx:alpine", "--replicas=2", "--port=80"))
      kubectl.run(listOf("-n", "shop", "expose", "deployment", "web", "--port=80"))
      kubectl.run(listOf("-n", "shop", "create", "deployment", "logger", "--image=busybox:1.37", "--",
                         "sh", "-c", "i=0; while true; do i=$((i+1)); echo \"order \$i paid\"; sleep 1; done"))
      kubectl.run(listOf("-n", "shop", "run", "broken", "--image=busybox:1.37", "--restart=Always", "--", "sh", "-c", "echo failing; exit 1"))
      kubectl.run(listOf("-n", "shop", "create", "configmap", "settings", "--from-literal=mode=fast"))
      kubectl.run(listOf("-n", "shop", "create", "secret", "generic", "db", "--from-literal=password=s3cret"))
      retry(240) { check("2/2" in kubectl.run(listOf("-n", "shop", "get", "deployment", "web"))) }
      retry(120) { check("1/1" in kubectl.run(listOf("-n", "shop", "get", "deployment", "logger"))) }

      val config = ConnectionConfig().apply { id = "k8s-test"; this.name = "k3s"; kind = DataKind.KUBERNETES; kubeConfig = kubeconfig.path; kubeNamespace = "shop" }
      (DataConnector.connect(config, null, null) as KubernetesSession).use { session ->
        assertEquals("shop", session.namespace)
        assertTrue(session.version, session.version.startsWith("v1.31"))

        // The tree.
        val top = session.children(null)
        assertEquals(listOf("Namespaces", "Cluster", "Port Forwards"), top.map { it.name })
        val shop = session.children(top[0]).single { it.name == "shop" }
        assertEquals("current", shop.detail)
        val kinds = session.children(shop).associateBy { it.name }
        assertTrue(kinds.keys.containsAll(listOf("Pods", "Deployments", "Services", "ConfigMaps", "Secrets", "Events")))
        val deployments = session.children(kinds.getValue("Deployments")).associateBy { it.name }
        assertEquals(setOf("web", "logger"), deployments.keys)
        assertEquals("2/2", deployments.getValue("web").detail)
        assertEquals(4, session.children(kinds.getValue("Pods")).size)
        val clusterKinds = session.children(top[1]).associateBy { it.name }
        assertEquals(1, session.children(clusterKinds.getValue("Nodes")).size)

        // The console.
        val table = session.execute("get pods -l app=web") as QueryResult.Table
        assertEquals(KubeKind.POD.columns, table.columns)
        assertEquals(2, table.rows.size)
        val all = session.execute("kubectl get deploy -A") as QueryResult.Table
        assertEquals("NAMESPACE", all.columns.first())
        assertTrue(all.rows.any { it[0] == "kube-system" })
        assertTrue((session.execute("describe deployment web -n shop") as QueryResult.Message).text.contains("Replicas:"))
        assertTrue((session.execute("get configmap settings -n shop -o yaml") as QueryResult.Message).text.contains("mode: fast"))
        assertTrue(WriteGuard.isWrite(session.consoleExtension, "scale deploy web --replicas=1 -n shop"))
        assertEquals("describe pods web -n shop",
                     session.previewQuery(DataNode(NodeKind.VIEW, "web", mapOf(KubernetesSession.NS to "shop", KubernetesSession.KIND to "POD", KubernetesSession.NAME to "web"))))

        // A resource, its events and its logs.
        val broken = retry(120) { session.events("shop", KubeKind.POD, "broken").also { check(it.any { e -> e.get("reason").asString == "BackOff" }) } }
        assertTrue(broken.all { it.getAsJsonObject("involvedObject").get("name").asString == "broken" })
        assertTrue(session.events("shop", warningsOnly = true).all { it.get("type").asString == "Warning" })
        assertTrue(session.describe(KubeKind.DEPLOYMENT, "shop", "web").contains("nginx:alpine"))
        val logs = retry(60) { kubectl.run(listOf("-n", "shop", "logs", "deployment/logger", "--tail", "3")).also { check(it.contains("paid")) } }
        assertTrue(logs, Regex("order \\d+ paid").containsMatchIn(logs))
        assertEquals("<hidden: 6 bytes>", Kube.redact(session.item(KubeKind.SECRET, "shop", "db")).getAsJsonObject("data").get("password").asString)

        // A port forward to the service answers HTTP.
        val forwards = KubePortForwards()
        try {
          val forward = forwards.start(session.kubectl, config.id, "shop", "service/web", 0, 80)
          val page = retry(30) {
            HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI("http://127.0.0.1:${forward.local}/")).build(), HttpResponse.BodyHandlers.ofString()).body()
          }
          assertTrue(page.contains("nginx"))
          assertEquals(listOf(forward), forwards.of(config.id))
          forwards.stop(forward)
          assertTrue(forwards.of(config.id).isEmpty())
        }
        finally {
          forwards.dispose()
        }

        // The MCP tools with the kubeconfig of the test.
        val tools = McpKubernetesTools(kubeconfig = kubeconfig.path, enabled = { true })
        fun mcp(tool: String, json: String): JsonObject = tools.call(tool, JsonParser.parseString(json).asJsonObject).asJsonObject
        val resources = mcp("k8s_resources", """{"kind":"deploy","namespace":"shop"}""")
        assertEquals(2, resources.get("total").asInt)
        assertEquals(KubeKind.DEPLOYMENT.columns, resources.getAsJsonArray("columns").map { it.asString })
        assertTrue(mcp("k8s_resources", """{"kind":"pods","all_namespaces":true}""").getAsJsonArray("rows").any { it.asJsonArray[0].asString == "kube-system" })
        val secret = mcp("k8s_get", """{"kind":"secret","name":"db","namespace":"shop"}""").get("yaml").asString
        assertTrue(secret, secret.contains("hidden: 6 bytes"))
        assertFalse(secret.contains("czNjcmV0"))
        assertTrue(mcp("k8s_describe", """{"kind":"svc","name":"web","namespace":"shop"}""").get("describe").asString.contains("Endpoints"))
        assertTrue(mcp("k8s_events", """{"namespace":"shop","kind":"pod","name":"broken","warnings":true}""").getAsJsonArray("events")
                     .any { it.asJsonObject.get("reason").asString == "BackOff" })
        val rollout = mcp("k8s_rollout", """{"name":"web","namespace":"shop"}""")
        assertTrue(rollout.get("status").asString, rollout.get("status").asString.contains("successfully rolled out"))
        assertEquals("nginx:alpine", rollout.getAsJsonArray("replicasets").single().asJsonObject.get("images").asString)
        assertTrue(mcp("k8s_pod_logs", """{"pod":"deployment/logger","namespace":"shop","tail":5,"grep":"paid"}""").get("lines").asInt > 0)
        assertTrue(runCatching { mcp("k8s_get", """{"kind":"widget","name":"x"}""") }.exceptionOrNull() is McpToolError)
        assertTrue(runCatching { mcp("k8s_get", """{"kind":"pod","name":"--all"}""") }.exceptionOrNull() is McpToolError)

        // A pasted kubeconfig: the password slot holds it, a private temporary file serves kubectl, and the close deletes it.
        val pastedConfig = ConnectionConfig().apply { id = "k8s-pasted"; this.name = "k3s pasted"; kind = DataKind.KUBERNETES; kubeNamespace = "shop" }
        val pasted = DataConnector.connect(pastedConfig, kubeconfig.readText(), null) as KubernetesSession
        val file = java.io.File(pasted.kubectl.kubeconfig)
        assertTrue(file.exists())
        assertFalse(file.path == kubeconfig.path)
        assertEquals(2, (pasted.execute("get deploy") as QueryResult.Table).rows.size)
        pasted.close()
        assertFalse(file.exists())
        assertTrue(runCatching { DataConnector.connect(pastedConfig, "not a kubeconfig", null) }.exceptionOrNull()?.message.orEmpty().contains("not a kubeconfig"))
        // The MCP tools read the pasted kubeconfig of a saved connection from the password safe.
        dev.restudio.data.model.DataConnections.getInstance().save(pastedConfig)
        dev.restudio.data.model.DataPasswords.set(pastedConfig.id, kubeconfig.readText())
        try {
          val viaConnection = McpKubernetesTools(enabled = { true }).call("k8s_resources", JsonParser.parseString("""{"connection":"k3s pasted","kind":"deploy"}""").asJsonObject).asJsonObject
          assertEquals(2, viaConnection.get("total").asInt)
        }
        finally {
          dev.restudio.data.model.DataPasswords.set(pastedConfig.id, null)
          dev.restudio.data.model.DataConnections.getInstance().remove(pastedConfig.id)
        }

        // The editors: the list of the pods, one deployment and the port forwards.
        checkSourceEditorUi(project, testRootDisposable, config, null, listOf(
          SourceTab.K8S_LIST to kinds.getValue("Pods"), SourceTab.K8S_RESOURCE to deployments.getValue("web"),
          SourceTab.K8S_FORWARDS to top[2]))
      }
    }
  }
}
