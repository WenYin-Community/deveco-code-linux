package org.deveco.code.session.ui.composer

import org.junit.Assert.assertEquals
import org.junit.Test
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.io.File

class ClipboardFilesTest {
    private fun fileListTransferable(files: List<File>): Transferable = object : Transferable {
        override fun getTransferData(flavor: DataFlavor): Any = files
        override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.javaFileListFlavor)
        override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor == DataFlavor.javaFileListFlavor
    }

    @Test
    fun `clipboardFiles prefers the system file list`() {
        val systemFiles = listOf(File("system.ets"), File("system.png"))
        val ideFiles = listOf(File("ide.txt"))
        assertEquals(systemFiles, clipboardFiles(fileListTransferable(systemFiles), ideFiles))
    }

    @Test
    fun `clipboardFiles falls back to the IDE file list`() {
        val ideFiles = listOf(File("ide.txt"))
        val textTransferable = object : Transferable {
            override fun getTransferData(flavor: DataFlavor): Any = "plain text"
            override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.stringFlavor)
            override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = false
        }
        assertEquals(ideFiles, clipboardFiles(textTransferable, ideFiles))
    }

    @Test
    fun `fileListFromPayload keeps only files in their original order`() {
        val first = File("first.ets")
        val second = File("second.txt")
        assertEquals(listOf(first, second), fileListFromPayload(listOf(first, "ignored", second)))
    }

    @Test
    fun `fileListFromPayload returns empty for plain text`() {
        assertEquals(emptyList<File>(), fileListFromPayload("plain text"))
    }
}
