package org.deveco.code.session.ui.composer

import com.intellij.openapi.ide.CopyPasteManager
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.io.File

internal object ClipboardFiles {
    fun read(): List<File> {
        val transferable = runCatching {
            Toolkit.getDefaultToolkit().systemClipboard.getContents(null)
        }.getOrNull()
        val idePayload = runCatching {
            CopyPasteManager.getInstance().getContents<Any>(DataFlavor.javaFileListFlavor)
        }.getOrNull()
        return clipboardFiles(transferable, idePayload)
    }
}

internal fun clipboardFiles(transferable: Transferable?, idePayload: Any?): List<File> =
    transferable?.let(::transferableFiles) ?: fileListFromPayload(idePayload)

internal fun fileListFromPayload(payload: Any?): List<File> = (payload as? List<*>)?.filterIsInstance<File>().orEmpty()
