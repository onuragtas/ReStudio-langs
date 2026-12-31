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

  fun `test a Kubernetes connection needs no port`() {
    // A new connection starts as PostgreSQL. The choice of Kubernetes puts its default port 0 into the hidden port field.
    val config = ConnectionConfig().apply { kind = DataKind.POSTGRESQL; name = "k" }
    val dialog = ConnectionDialog(project, config, null)
    try {
      kindBox(dialog).selectedItem = DataKind.KUBERNETES
      assertEquals("0", portField(dialog).text)
      assertNull(validate(dialog))
      // A database connection still needs its port.
      kindBox(dialog).selectedItem = DataKind.POSTGRESQL
      portField(dialog).text = "0"
      assertNotNull(validate(dialog))
    }
    finally {
      Disposer.dispose(dialog.disposable)
    }
  }

  fun `test the port field is optional and only a typed port is checked`() {
    val config = ConnectionConfig().apply { kind = DataKind.REDIS; name = "r" }
    val dialog = ConnectionDialog(project, config, null)
    try {
      setText(dialog, "hostField", "127.0.0.1")
      // An empty port is valid: it falls back to the default port of the kind.
      portField(dialog).text = ""
      assertFalse(isPortError(dialog))
      // A typed, out-of-range port is an error.
      portField(dialog).text = "99999"
      assertTrue(isPortError(dialog))
      // A URL carries the port, so the separate field is not checked.
      setText(dialog, "urlField", "redis://127.0.0.1:6379/0")
      portField(dialog).text = "abc"
      assertFalse(isPortError(dialog))
    }
    finally {
      Disposer.dispose(dialog.disposable)
    }
  }

  private fun isPortError(dialog: ConnectionDialog): Boolean =
    (validate(dialog) as? com.intellij.openapi.ui.ValidationInfo)?.message == DataBundle.message("dialog.error.port")

  private fun setText(dialog: ConnectionDialog, field: String, value: String) {
    (ConnectionDialog::class.java.getDeclaredField(field).apply { isAccessible = true }.get(dialog) as javax.swing.JTextField).text = value
  }

  private fun validate(dialog: ConnectionDialog): Any? =
    ConnectionDialog::class.java.getDeclaredMethod("doValidate").apply { isAccessible = true }.invoke(dialog)

  private fun portField(dialog: ConnectionDialog): javax.swing.JTextField =
    ConnectionDialog::class.java.getDeclaredField("portField").apply { isAccessible = true }.get(dialog) as javax.swing.JTextField

  @Suppress("UNCHECKED_CAST")
  private fun kindBox(dialog: ConnectionDialog): JComboBox<DataKind> =
    ConnectionDialog::class.java.getDeclaredField("kindBox").apply { isAccessible = true }.get(dialog) as JComboBox<DataKind>
}
