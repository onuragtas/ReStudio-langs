package dev.restudio.data.ui

import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds

/**
 * A Kubernetes connection in the Databases tool window against a k3s cluster in Docker: the tree, the list of the pods
 * and a deployment with its logs. The IDE uses a kubeconfig of its own.
 */
class KubernetesUiTest {
  @Test
  fun kubernetesClusterInTheTree() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val name = "restudio-ui-k3s"
    val port = Docker.freePort()
    Docker.cleanup(name) {
      Docker.run("run", "-d", "--privileged", "--name", name, "-p", "127.0.0.1:$port:6443", "rancher/k3s:v1.31.4-k3s1", "server", "--disable", "traefik")
      val kubeconfig = Files.createTempFile("restudio-ui-k3s", ".yaml").toFile().apply { deleteOnExit() }
      Docker.retry(120) {
        val text = Docker.run("exec", name, "cat", "/etc/rancher/k3s/k3s.yaml")
        check("server:" in text)
        kubeconfig.writeText(text.replace("https://127.0.0.1:6443", "https://127.0.0.1:$port"))
      }
      fun kubectl(vararg args: String) = Docker.run("exec", name, "kubectl", *args)
      Docker.retry(180) { check(" Ready " in kubectl("get", "nodes") + " ") }
      kubectl("create", "namespace", "shop")
      Docker.retry(60) { kubectl("get", "serviceaccount", "default", "-n", "shop") }
      kubectl("-n", "shop", "create", "deployment", "web", "--image=nginx:alpine", "--replicas=2", "--port=80")
      kubectl("-n", "shop", "expose", "deployment", "web", "--port=80")
      kubectl("-n", "shop", "create", "deployment", "logger", "--image=busybox:1.37", "--",
              "sh", "-c", "i=0; while true; do i=$((i+1)); echo \"order \$i paid by card\"; sleep 1; done")
      kubectl("-n", "shop", "run", "broken", "--image=busybox:1.37", "--restart=Always", "--", "sh", "-c", "echo failing; exit 1")
      Docker.retry(240) { check("2/2" in kubectl("-n", "shop", "get", "deployment", "web")) }
      Docker.retry(120) { check("1/1" in kubectl("-n", "shop", "get", "deployment", "logger")) }

      val connection = SeedConnection("ui-k3s", "k3s", "Kubernetes", kubeConfig = kubeconfig.path, kubeNamespace = "shop")
      UiTestIde.run("kubernetesClusterInTheTree", UiTestIde.newProject("k3s"), listOf(connection)) {
        resizeIde(1440, 860)
        val tree = openDatabases()
        tree.open("k3s", "Namespaces", "shop", "Pods")
        tree.doubleClickPath("k3s", "Namespaces", "shop", "Pods", fullMatch = false)
        val pods = ui.dataTable("//div[@class='EditorsSplitters']//div[@class='JBTable' and @accessiblename='Pods']")
        waitFor("The pod list shows the four pods", 90.seconds, getter = { pods.rowCount() }, checker = { it == 4 })
        hideDatabases()
        Thread.sleep(1500)
        val window = "//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"
        ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("k8s-pods.png"))

        val databases = openDatabases()
        databases.open("k3s", "Namespaces", "shop", "Deployments", "logger")
        databases.doubleClickPath("k3s", "Namespaces", "shop", "Deployments", "logger", fullMatch = false)
        // The "Databases" tool window on the right leaves a narrow editor, so the test closes it.
        hideDatabases()
        val overview = ui.dataTable("//div[@class='EditorsSplitters']//div[@class='JBTable' and @accessiblename='Overview']")
        waitFor("The deployment shows its overview", 60.seconds, getter = { overview.rowCount() }, checker = { it >= 5 })
        Thread.sleep(1000)
        ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("k8s-deployment.png"))
        selectTab("Logs")
        waitFor("The logs show the orders", 60.seconds) {
          ui.xx("//div[@class='EditorsSplitters']//div[@class='EditorComponentImpl']").list().any { editor -> editor.getAllTexts().any { "paid by card" in it.text } }
        }
        Thread.sleep(1500)
        ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("k8s-logs.png"))
      }
    }
  }
}
