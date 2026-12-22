package dev.restudio.data

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.ui.ConnectionDialog
import javax.swing.JComboBox

/** The connection dialog keeps a pasted kubeconfig in the password slot, and a password for the other kinds. */
class KubeconfigDialogTest : BasePlatformTestCase() {
  private val content = "apiVersion: v1\nclusters: []\ncontexts: []\nusers: []\n"

  fun `test a Kubernetes connection gives the pasted kubeconfig as its password`() {
    val config = ConnectionConfig().apply { kind = DataKind.KUBERNETES; name = "k" }
    val dialog = ConnectionDialog(project, config, content)
    try {
      assertEquals(content.trim(), dialog.password)
      // A change of the kind gives the password field again, which is empty for a former Kubernetes connection.
      kindBox(dialog).selectedItem = DataKind.POSTGRESQL
      assertEquals("", dialog.password)
    }
    finally {
      Disposer.dispose(dialog.disposable)
    }
  }

  fun `test a database connection keeps its password`() {
    val config = ConnectionConfig().apply { kind = DataKind.POSTGRESQL; name = "p" }
    val dialog = ConnectionDialog(project, config, "secret")
    try {
      assertEquals("secret", dialog.password)
      kindBox(dialog).selectedItem = DataKind.KUBERNETES
      assertEquals("", dialog.password)
    }
    finally {
      Disposer.dispose(dialog.disposable)
    }
  }

  @Suppress("UNCHECKED_CAST")
  private fun kindBox(dialog: ConnectionDialog): JComboBox<DataKind> =
    ConnectionDialog::class.java.getDeclaredField("kindBox").apply { isAccessible = true }.get(dialog) as JComboBox<DataKind>
}
