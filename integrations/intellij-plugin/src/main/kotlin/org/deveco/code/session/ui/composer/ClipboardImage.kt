package org.deveco.code.session.ui.composer

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.io.FileUtil
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import javax.imageio.ImageIO

/** Clipboard image intake for the composer. Kept separate from the Compose
 * surface so the AWT/ImageIO work has one explicit boundary. */
internal object ClipboardImage {
    fun read(): BufferedImage? {
        val clipboard = runCatching { Toolkit.getDefaultToolkit().systemClipboard }.getOrNull() ?: return null
        val flavors = runCatching { clipboard.availableDataFlavors.toList() }.getOrDefault(emptyList())
        // Copying an image file in Finder/Explorer exposes a file list rather than
        // an image flavor. Prefer it: it keeps the full-resolution source.
        imageFromFileList(clipboard)?.let { return it }
        ideFileListImage()?.let { return it }
        // Rich text often carries an embedded image representation. Pasting text is
        // the expected result there, so leave those clipboards to the text field.
        val hasHtml = flavors.any { it.mimeType.equals("text/html", ignoreCase = true) }
        if (!hasHtml) {
            imageFromImageFlavor(clipboard)?.let { return it }
        }
        imageFromImageStream(clipboard, flavors)?.let { return it }
        imageFromStringPath(clipboard)?.let { return it }
        return ideImage()
    }

    /** Some file managers copy an image as its path/URL text rather than a file
     * list; treat a single-line string that resolves to an image file as one. */
    private fun imageFromStringPath(clipboard: java.awt.datatransfer.Clipboard): BufferedImage? {
        if (!runCatching { clipboard.isDataFlavorAvailable(DataFlavor.stringFlavor) }.getOrDefault(false)) {
            return null
        }
        val text = runCatching { clipboard.getData(DataFlavor.stringFlavor) as? String }
            .getOrNull()?.trim() ?: return null
        if (text.isEmpty() || text.length > 4096 || text.contains('\n')) return null
        val file = if (text.startsWith("file:", ignoreCase = true)) {
            runCatching { File(java.net.URI(text)) }.getOrNull()
        } else {
            File(text)
        } ?: return null
        if (!file.isFile) return null
        return runCatching { ImageIO.read(file) }.getOrNull()
    }

    /** IntelliJ routes macOS pasteboard data through its own manager, which can
     * still serve an image when the AWT clipboard view comes back empty. */
    private fun ideImage(): BufferedImage? {
        val data: Any? = runCatching { CopyPasteManager.getInstance().getContents<Any>(DataFlavor.imageFlavor) }
            .getOrNull()
        val source = data as? java.awt.Image ?: return null
        return copyOf(source)
    }

    private fun ideFileListImage(): BufferedImage? {
        val files = runCatching {
            CopyPasteManager.getInstance().getContents<Any>(DataFlavor.javaFileListFlavor) as? List<*>
        }.getOrNull() ?: return null
        return files.filterIsInstance<File>()
            .asSequence()
            .mapNotNull { file -> runCatching { ImageIO.read(file) }.getOrNull() }
            .firstOrNull()
    }

    private fun imageFromFileList(clipboard: java.awt.datatransfer.Clipboard): BufferedImage? {
        if (!runCatching { clipboard.isDataFlavorAvailable(DataFlavor.javaFileListFlavor) }.getOrDefault(false)) {
            return null
        }
        val files = runCatching {
            clipboard.getData(DataFlavor.javaFileListFlavor) as? List<*>
        }.getOrNull() ?: return null
        return files.filterIsInstance<File>()
            .asSequence()
            .mapNotNull { file -> runCatching { ImageIO.read(file) }.getOrNull() }
            .firstOrNull()
    }

    private fun imageFromImageFlavor(clipboard: java.awt.datatransfer.Clipboard): BufferedImage? {
        if (!runCatching { clipboard.isDataFlavorAvailable(DataFlavor.imageFlavor) }.getOrDefault(false)) return null
        val source = runCatching { clipboard.getData(DataFlavor.imageFlavor) as? java.awt.Image }.getOrNull()
            ?: return null
        return copyOf(source)
    }

    private fun imageFromImageStream(
        clipboard: java.awt.datatransfer.Clipboard,
        flavors: List<DataFlavor>,
    ): BufferedImage? {
        val flavor = flavors.firstOrNull {
            it.mimeType.startsWith("image/", ignoreCase = true) && it != DataFlavor.imageFlavor
        } ?: return null
        val bytes = runCatching {
            when (val data = clipboard.getData(flavor)) {
                is InputStream -> data.use { it.readBytes() }
                is ByteArray -> data
                else -> null
            }
        }.getOrNull() ?: return null
        return runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull()
    }

    private fun copyOf(source: java.awt.Image): BufferedImage? {
        val width = source.getWidth(null)
        val height = source.getHeight(null)
        if (width <= 0 || height <= 0) return null
        val copy = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val graphics: Graphics2D = copy.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            graphics.drawImage(source, 0, 0, null)
        } finally {
            graphics.dispose()
        }
        return copy
    }

    fun toPngBytes(image: BufferedImage): ByteArray? {
        val out = ByteArrayOutputStream()
        return runCatching {
            ImageIO.write(image, "png", out)
            out.toByteArray()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** Text the platform paste would insert for this clipboard, if any. Used to
     * undo the filename snippet that accompanies file copies in Finder. */
    fun readText(): String? {
        val clipboard = runCatching { Toolkit.getDefaultToolkit().systemClipboard }.getOrNull() ?: return null
        val available = runCatching { clipboard.isDataFlavorAvailable(DataFlavor.stringFlavor) }
            .getOrDefault(false)
        if (!available) return null
        return runCatching { clipboard.getData(DataFlavor.stringFlavor) as? String }.getOrNull()
    }

    fun decode(bytes: ByteArray): BufferedImage? = runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull()

    fun extension(bytes: ByteArray): String {
        val reader = runCatching {
            ImageIO.createImageInputStream(ByteArrayInputStream(bytes))?.use { input ->
                ImageIO.getImageReaders(input).asSequence().firstOrNull()
            }
        }.getOrNull()
        return try {
            when (reader?.formatName?.lowercase()) {
                "jpeg" -> "jpg"
                "bmp", "gif", "png", "webp" -> reader.formatName.lowercase()
                else -> "png"
            }
        } finally {
            reader?.dispose()
        }
    }

    fun copyImageToClipboard(bytes: ByteArray): Boolean {
        val image = decode(bytes) ?: return false
        return runCatching {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(
                object : Transferable {
                    override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.imageFlavor)

                    override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor == DataFlavor.imageFlavor

                    @Throws(UnsupportedFlavorException::class, IOException::class)
                    override fun getTransferData(flavor: DataFlavor): Any =
                        if (isDataFlavorSupported(flavor)) image else throw UnsupportedFlavorException(flavor)
                },
                null,
            )
            true
        }.getOrDefault(false)
    }

    fun save(bytes: ByteArray): File {
        val dir = File(FileUtil.getTempDirectory(), "deveco-code/paste")
        dir.mkdirs()
        val file = File(dir, "pasted-image-${System.currentTimeMillis()}-${System.nanoTime()}.png")
        file.writeBytes(bytes)
        return file
    }
}
