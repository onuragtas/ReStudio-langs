package dev.restudio.data

import com.google.gson.JsonParser
import dev.restudio.data.k8s.Kube
import dev.restudio.data.k8s.KubeKind
import dev.restudio.data.k8s.KubernetesSession
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.WriteGuard
import dev.restudio.data.ui.KubeOverview
import junit.framework.TestCase
import java.time.Duration
import java.time.Instant

class KubernetesTest : TestCase() {
  private val now = Instant.parse("2026-12-22T12:00:00Z")

  private val pod = JsonParser.parseString("""{"kind":"Pod","metadata":{"name":"web-1","namespace":"shop","creationTimestamp":"2026-12-22T11:00:00Z",
    "labels":{"app":"web"},"ownerReferences":[{"kind":"ReplicaSet","name":"web-5d"}]},
    "spec":{"nodeName":"node-a","containers":[{"name":"web","image":"nginx:alpine","ports":[{"containerPort":80}]},{"name":"sidecar","image":"busybox"}]},
    "status":{"phase":"Running","podIP":"10.0.0.7","qosClass":"BestEffort","containerStatuses":[
      {"name":"web","image":"nginx:alpine","ready":true,"restartCount":0,"state":{"running":{}}},
      {"name":"sidecar","image":"busybox","ready":false,"restartCount":4,"state":{"waiting":{"reason":"CrashLoopBackOff"}},
       "lastState":{"terminated":{"reason":"Error","exitCode":1,"finishedAt":"2026-12-22T11:58:00Z"}}}]}}""").asJsonObject

  fun `test the columns of kubectl get`() {
    assertEquals(listOf("web-1", "1/2", "CrashLoopBackOff", "4", "60m", "10.0.0.7", "node-a"), KubeKind.POD.row(pod, now))
    assertEquals("CrashLoopBackOff · 1/2 · ↻4", KubeKind.POD.summary(pod))
    val deployment = JsonParser.parseString("""{"kind":"Deployment","metadata":{"name":"web","creationTimestamp":"2026-12-20T12:00:00Z"},
      "spec":{"replicas":3,"template":{"spec":{"containers":[{"name":"web","image":"nginx:1.27"},{"name":"log","image":"fluent"}]}}},
      "status":{"readyReplicas":2,"updatedReplicas":3,"availableReplicas":2}}""").asJsonObject
    assertEquals(listOf("web", "2/3", "3", "2", "2d", "nginx:1.27,fluent"), KubeKind.DEPLOYMENT.row(deployment, now))
    assertEquals(listOf("web", "log"), Kube.containers(deployment))
    val service = JsonParser.parseString("""{"kind":"Service","metadata":{"name":"web","creationTimestamp":"2026-12-22T11:59:30Z"},
      "spec":{"type":"NodePort","clusterIP":"10.43.0.9","ports":[{"port":80,"nodePort":30080,"protocol":"TCP"}]},"status":{"loadBalancer":{}}}""").asJsonObject
    assertEquals(listOf("web", "NodePort", "10.43.0.9", "<none>", "80:30080/TCP", "30s"), KubeKind.SERVICE.row(service, now))
    assertEquals(listOf(80), Kube.ports(service))
    assertEquals(listOf(80), Kube.ports(pod))
    val event = JsonParser.parseString("""{"type":"Warning","reason":"BackOff","count":7,"message":"Back-off restarting\nfailed container",
      "lastTimestamp":"2026-12-22T11:55:00Z","involvedObject":{"kind":"Pod","name":"web-1"},"metadata":{"creationTimestamp":"2026-12-22T11:00:00Z"}}""").asJsonObject
    assertEquals(listOf("5m (x7)", "Warning", "BackOff", "pod/web-1", "Back-off restarting failed container"), KubeKind.EVENT.row(event, now))
    val node = JsonParser.parseString("""{"metadata":{"name":"node-a","creationTimestamp":"2026-12-01T12:00:00Z","labels":{"node-role.kubernetes.io/control-plane":"true"}},
      "spec":{"unschedulable":true},"status":{"conditions":[{"type":"Ready","status":"True"}],"nodeInfo":{"kubeletVersion":"v1.36.8"},
      "addresses":[{"type":"InternalIP","address":"172.18.0.2"}]}}""").asJsonObject
    assertEquals(listOf("node-a", "Ready,SchedulingDisabled", "control-plane", "21d", "v1.36.8", "172.18.0.2"), KubeKind.NODE.row(node, now))
  }

  fun `test the status of a pod`() {
    fun status(json: String) = Kube.podStatus(JsonParser.parseString(json).asJsonObject)
    assertEquals("Terminating", status("""{"metadata":{"deletionTimestamp":"2026-12-22T11:00:00Z"},"status":{"phase":"Running"}}"""))
    assertEquals("Evicted", status("""{"metadata":{},"status":{"phase":"Failed","reason":"Evicted"}}"""))
    assertEquals("Init:ImagePullBackOff", status("""{"metadata":{},"status":{"phase":"Pending","initContainerStatuses":[{"state":{"waiting":{"reason":"ImagePullBackOff"}}}]}}"""))
    assertEquals("OOMKilled", status("""{"metadata":{},"status":{"phase":"Running","containerStatuses":[{"state":{"terminated":{"reason":"OOMKilled","exitCode":137}}}]}}"""))
    assertEquals("Pending", status("""{"metadata":{},"status":{"phase":"Pending"}}"""))
  }

  fun `test the age texts`() {
    assertEquals("45s", Kube.duration(Duration.ofSeconds(45)))
    assertEquals("12m", Kube.duration(Duration.ofMinutes(12)))
    assertEquals("3h5m", Kube.duration(Duration.ofMinutes(185)))
    assertEquals("20h", Kube.duration(Duration.ofHours(20)))
    assertEquals("4d", Kube.duration(Duration.ofDays(4)))
    assertEquals("5m30s", Kube.duration(Duration.ofSeconds(330)))
    assertEquals("60m", Kube.duration(Duration.ofMinutes(60)))
    assertEquals("4d5h", Kube.duration(Duration.ofHours(101)))
    assertEquals("400d", Kube.duration(Duration.ofDays(400)))
    assertEquals("3y15d", Kube.duration(Duration.ofDays(3 * 365 + 15)))
    assertEquals("", Kube.age(""))
  }

  fun `test a secret never shows its values and the YAML has no server noise`() {
    val secret = JsonParser.parseString("""{"kind":"Secret","type":"Opaque","metadata":{"name":"db","managedFields":[{"manager":"kubectl"}],
      "annotations":{"kubectl.kubernetes.io/last-applied-configuration":"{}"}},"data":{"password":"czNjcmV0"},"stringData":{"user":"app"}}""").asJsonObject
    val yaml = KubernetesSession.yaml(secret)
    assertTrue(yaml, yaml.contains("password: '<hidden: 6 bytes>'") || yaml.contains("password: <hidden: 6 bytes>"))
    assertFalse(yaml.contains("czNjcmV0"))
    assertFalse(yaml.contains("app\n"))
    assertFalse(yaml.contains("managedFields"))
    assertFalse(yaml.contains("last-applied"))
    assertTrue(KubernetesSession.yaml(secret, showSecrets = true).contains("czNjcmV0"))
    // The source object does not change.
    assertEquals("czNjcmV0", secret.getAsJsonObject("data").get("password").asString)
  }

  fun `test the commands of the console that only read`() {
    for (line in listOf("get pods -n shop", "kubectl describe deploy web", "logs web-1 --tail 5", "rollout status deploy/web", "rollout history deploy/web",
                        "config get-contexts", "top pods", "auth can-i list pods", "")) {
      assertFalse(line, WriteGuard.isWrite("kubectl", line))
    }
    for (line in listOf("scale deploy web --replicas=0", "delete pod web-1", "rollout restart deploy/web", "apply -f x.yaml", "exec web-1 -- rm -rf /",
                        "config use-context prod", "get pods\ndelete pod x")) {
      assertTrue(line, WriteGuard.isWrite("kubectl", line))
    }
    assertEquals(listOf("logs", "web", "--since", "1h", "-l", "app=a b"), KubernetesSession.split("logs web --since 1h -l 'app=a b'"))
    assertEquals(listOf("get", ""), KubernetesSession.split("get \"\""))
  }

  fun `test the names of the kinds`() {
    assertEquals(KubeKind.DEPLOYMENT, KubeKind.of("deploy"))
    assertEquals(KubeKind.DEPLOYMENT, KubeKind.of("deployments"))
    assertEquals(KubeKind.DEPLOYMENT, KubeKind.of("Deployment"))
    assertEquals(KubeKind.SERVICE, KubeKind.of("svc"))
    assertEquals(KubeKind.PVC, KubeKind.of("pvc"))
    assertEquals(KubeKind.HPA, KubeKind.of("hpa"))
    assertNull(KubeKind.of("widgets"))
    assertEquals("PersistentVolumeClaim", KubernetesSession.kindName(KubeKind.PVC))
    assertEquals("Pod", KubernetesSession.kindName(KubeKind.POD))
  }

  fun `test the overview of a pod`() {
    val rows = KubeOverview.rows(pod).toMap()
    assertEquals("CrashLoopBackOff", rows["Status"])
    assertEquals("ReplicaSet/web-5d", rows["Owner"])
    assertTrue(rows.getValue("Container sidecar").contains("restarts=4"))
    assertEquals("Error exit=1 at 2026-12-22T11:58:00Z", rows["  last termination"])
  }

  fun `test a pasted kubeconfig goes into a private file`() {
    val content = "apiVersion: v1\nclusters:\n- name: a\ncontexts:\n- name: a\nusers:\n- name: a\n"
    assertTrue(dev.restudio.data.k8s.KubeconfigFiles.looksLikeKubeconfig(content))
    assertFalse(dev.restudio.data.k8s.KubeconfigFiles.looksLikeKubeconfig("hello"))
    assertFalse(dev.restudio.data.k8s.KubeconfigFiles.looksLikeKubeconfig("clusters: []"))
    val file = dev.restudio.data.k8s.KubeconfigFiles.write(content)
    try {
      assertEquals(content, file.readText())
      val permissions = java.nio.file.Files.getPosixFilePermissions(file.toPath())
      assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"), permissions)
      assertTrue(runCatching { dev.restudio.data.k8s.KubeconfigFiles.write("password: x") }.exceptionOrNull() is IllegalArgumentException)
      val shared = dev.restudio.data.k8s.KubeconfigFiles.forConnection("c1", content)
      assertSame(shared, dev.restudio.data.k8s.KubeconfigFiles.forConnection("c1", content))
      assertNotSame(shared, dev.restudio.data.k8s.KubeconfigFiles.forConnection("c1", content + "# changed\n"))
      assertFalse(shared.exists())
    }
    finally {
      file.delete()
    }
  }

  fun `test the Kubernetes kind`() {
    assertTrue(DataKind.KUBERNETES.hasConsole)
    assertFalse(DataKind.KUBERNETES.hasLogs)
    assertNull(dev.restudio.data.discover.KindWords.ofPort(0))
  }
}
