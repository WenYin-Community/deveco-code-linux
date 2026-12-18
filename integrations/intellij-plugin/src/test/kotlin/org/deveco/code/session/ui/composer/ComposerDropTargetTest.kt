package org.deveco.code.session.ui.composer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.awt.GraphicsEnvironment
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetAdapter
import java.awt.dnd.DropTargetDropEvent
import java.io.File
import java.nio.file.Files
import javax.swing.JPanel

class ComposerDropTargetTest {

    // A minimal AWT transferable that only carries a javaFileListFlavor payload,
    // mirroring what an OS file-manager drag ships on Windows.
    private fun fileListTransferable(files: List<File>): Transferable = object : Transferable {
        override fun getTransferData(flavor: DataFlavor): Any = files
        override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.javaFileListFlavor)
        override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor == DataFlavor.javaFileListFlavor
    }

    @Test
    fun `transferableFiles reads the javaFileListFlavor payload in order`() {
        val dir = Files.createTempDirectory("drop-test").toFile()
        try {
            val files = listOf(File(dir, "page.ets"), File(dir, "logo.png"))
            assertEquals(files, transferableFiles(fileListTransferable(files)))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `transferableFiles preserves dragged folders`() {
        val root = Files.createTempDirectory("drop-folder-test").toFile()
        try {
            val folder = File(root, "src").apply { mkdirs() }
            val file = File(root, "README.md").apply { createNewFile() }
            assertEquals(listOf(folder, file), transferableFiles(fileListTransferable(listOf(folder, file))))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `transferableFiles returns null when the flavor is unsupported`() {
        val textTransferable = object : Transferable {
            override fun getTransferData(flavor: DataFlavor): Any = "plain text"
            override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.stringFlavor)
            override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = false
        }
        assertNull(transferableFiles(textTransferable))
    }

    // The skiko surface joins the panel subtree asynchronously — after the
    // install and while the panel is already showing — so HierarchyEvents
    // (which never reach the parent on child additions) cannot cover it. The
    // install must keep a ContainerListener armed so late additions get a
    // DropTarget, and removals leave neither target nor listener behind.
    // ContainerEvents dispatch synchronously on the mutating thread, so the
    // assertions below need no event pump. DropTarget construction throws
    // HeadlessException, so the whole scenario only runs with a display.
    @Test
    fun `components added after install get a drop target and removal clears it`() {
        assumeFalse(GraphicsEnvironment.isHeadless())
        val root = JPanel()
        val child = JPanel()
        val grandchild = JPanel()
        child.add(grandchild)
        root.add(child)
        val handle = installComposerFileDrop(root, { null }, { true }, { })
        try {
            assertNotNull(root.dropTarget)
            assertNotNull(child.dropTarget)
            assertNotNull(grandchild.dropTarget)
            assertTrue(root.containerListeners.contains(handle.coverage))
            assertTrue(child.containerListeners.contains(handle.coverage))
            assertTrue(root.hierarchyListeners.contains(handle.hierarchyListener))

            val late = JPanel()
            val lateDeep = JPanel()
            late.add(lateDeep)
            child.add(late)
            assertNotNull(late.dropTarget)
            assertNotNull(lateDeep.dropTarget)
            assertTrue(late.containerListeners.contains(handle.coverage))

            child.remove(late)
            assertNull(late.dropTarget)
            assertNull(lateDeep.dropTarget)
            assertEquals(0, late.containerListeners.size)
            assertEquals(0, lateDeep.containerListeners.size)
            // Sibling coverage survives the removal.
            assertNotNull(grandchild.dropTarget)
        } finally {
            detachComposerFileDrop(root, handle)
        }
        assertNull(root.dropTarget)
        assertNull(child.dropTarget)
        assertNull(grandchild.dropTarget)
        assertEquals(0, root.containerListeners.size)
        assertEquals(0, child.containerListeners.size)
        assertEquals(0, root.hierarchyListeners.size)
    }

    // The panel host is shared with tabs that embed their own DnD targets
    // (the terminal's drag-to-paste, CEF's own): a claim must remember the
    // target it replaced and put it back when the embed leaves the host.
    @Test
    fun `a foreign drop target is restored when its component leaves`() {
        assumeFalse(GraphicsEnvironment.isHeadless())
        val root = JPanel()
        val embed = JPanel()
        val foreign = DropTarget(
            embed,
            DnDConstants.ACTION_COPY,
            object : DropTargetAdapter() {
                override fun drop(e: DropTargetDropEvent) { }
            },
            true,
        )
        root.add(embed)
        val handle = installComposerFileDrop(root, { null }, { true }, { })
        try {
            assertNotNull(embed.dropTarget)
            assertTrue(embed.dropTarget !== foreign)
            root.remove(embed)
            assertEquals(foreign, embed.dropTarget)
        } finally {
            detachComposerFileDrop(root, handle)
        }
    }

    // While the claim gate is closed, arriving components (a browser or
    // terminal embed mounting on its own tab) must stay untouched; the host
    // re-claims the subtree explicitly once its composer composes.
    @Test
    fun `arrivals while the claim gate is closed stay untouched`() {
        assumeFalse(GraphicsEnvironment.isHeadless())
        val root = JPanel()
        var claimOpen = false
        val handle = installComposerFileDrop(root, { null }, { true }, { }, { claimOpen })
        try {
            val late = JPanel()
            root.add(late)
            assertNull(late.dropTarget)
            assertTrue(root.containerListeners.contains(handle.coverage))

            claimOpen = true
            handle.coverage.attach(root)
            assertNotNull(late.dropTarget)
        } finally {
            detachComposerFileDrop(root, handle)
        }
        assertNull(root.dropTarget)
    }

    // AWT does not dedup same-instance listener registrations, so repeated
    // re-cover walks (panel showing transitions, side-chat activations) must
    // neither stack registrations nor recreate DropTargets for components
    // still carrying our claim — one detach removal has to keep cancelling
    // exactly one registration.
    @Test
    fun `re-cover walks neither stack registrations nor recreate targets`() {
        assumeFalse(GraphicsEnvironment.isHeadless())
        val root = JPanel()
        val child = JPanel()
        val grandchild = JPanel()
        child.add(grandchild)
        root.add(child)
        val handle = installComposerFileDrop(root, { null }, { true }, { })
        try {
            val rootTarget = root.dropTarget
            val childTarget = child.dropTarget
            repeat(5) { handle.coverage.attach(root) }
            assertEquals(1, root.containerListeners.count { it === handle.coverage })
            assertEquals(1, child.containerListeners.count { it === handle.coverage })
            assertEquals(rootTarget, root.dropTarget)
            assertEquals(childTarget, child.dropTarget)
        } finally {
            detachComposerFileDrop(root, handle)
        }
        assertEquals(0, root.containerListeners.size)
        assertEquals(0, child.containerListeners.size)
        assertEquals(0, grandchild.containerListeners.size)
    }

    // The platform binds its own DropTarget into the skiko subtree after ours;
    // a re-cover must reclaim the component WITHOUT stacking another listener
    // registration, and the original foreign target must remain the one a
    // later detach restores.
    @Test
    fun `a replaced claim is reclaimed without stacking registrations`() {
        assumeFalse(GraphicsEnvironment.isHeadless())
        val root = JPanel()
        val foreign = DropTarget(
            root,
            DnDConstants.ACTION_COPY,
            object : DropTargetAdapter() {
                override fun drop(e: DropTargetDropEvent) { }
            },
            true,
        )
        val handle = installComposerFileDrop(root, { null }, { true }, { })
        try {
            val ours = root.dropTarget
            assertTrue(ours !== foreign)
            val platform = DropTarget(
                root,
                DnDConstants.ACTION_COPY,
                object : DropTargetAdapter() {
                    override fun drop(e: DropTargetDropEvent) { }
                },
                true,
            )
            handle.coverage.attach(root)
            assertNotNull(root.dropTarget)
            assertTrue(root.dropTarget !== platform)
            assertTrue(root.dropTarget !== ours)
            assertEquals(1, root.containerListeners.count { it === handle.coverage })
        } finally {
            detachComposerFileDrop(root, handle)
        }
        assertEquals(foreign, root.dropTarget)
    }
}
