package dev.restudio.data

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.ai.agent.AgentPanel
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.io.File
import java.nio.file.Files
import javax.swing.TransferHandler

class AgentPanelTest : BasePlatformTestCase() {
  private class FileList(private val files: List<File>) : Transferable {
    override fun getTransferDataFlavors() = arrayOf(DataFlavor.javaFileListFlavor)
    override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.javaFileListFlavor
    override fun getTransferData(flavor: DataFlavor): Any = if (isDataFlavorSupported(flavor)) files else throw java.awt.datatransfer.UnsupportedFlavorException(flavor)
  }

  fun `test copied files become attachments`() {
    val folder = Files.createTempDirectory("agent-paste")
    val panel = AgentPanel(project)
    try {
      val capture = Files.write(folder.resolve("trace.pcap"), byteArrayOf(1, 2, 3))
      val notes = Files.writeString(folder.resolve("notes.txt"), "text")

      // Cmd+V through the IDE paste action.
      CopyPasteManager.getInstance().setContents(FileList(listOf(capture.toFile())))
      assertTrue(panel.pasteFiles())
      assertEquals(listOf(capture), panel.pendingFiles)

      // A paste or a drop through Swing.
      val handler = panel.inputComponent.transferHandler
      assertTrue(handler.importData(TransferHandler.TransferSupport(panel.inputComponent, FileList(listOf(notes.toFile(), capture.toFile())))))
      assertEquals(listOf(capture, notes), panel.pendingFiles)

      // Text is not a file.
      CopyPasteManager.getInstance().setContents(StringSelection("only text"))
      assertFalse(panel.pasteFiles())
      assertEquals(2, panel.pendingFiles.size)
    }
    finally {
      Disposer.dispose(panel)
      folder.toFile().deleteRecursively()
    }
  }
}
