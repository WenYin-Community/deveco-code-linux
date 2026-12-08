package org.deveco.code.session.ui.composer

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.testFramework.LightPlatformTestCase
import com.intellij.testFramework.LightVirtualFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class AttachmentFileChooserTest : LightPlatformTestCase() {

    fun testResolverFallsBackWhenPreferredDirectoryIsMissing() {
        val missing = File(tempDirPath, "deleted-project").path.replace('\\', '/')
        val fallback = File(tempDirPath, "fallback").path.replace('\\', '/')
        val fallbackDirectory = LightVirtualFile(fallback)
        val attempted = mutableListOf<String>()

        val resolved = resolveFirstAttachmentDirectory(sequenceOf(missing, fallback)) { path ->
            attempted.add(path)
            fallbackDirectory.takeIf { path == fallback }
        }

        assertSame(fallbackDirectory, resolved)
        assertEquals(listOf(missing, fallback), attempted)
    }

    fun testActionUsesResolvedDirectoryAndForwardsSelectedFiles() {
        val initialDirectory = LightVirtualFile("project-root")
        val selectedFile = LightVirtualFile("selected.txt")
        var chosenInitialDirectory: String? = null
        var forwarded: Array<com.intellij.openapi.vfs.VirtualFile>? = null

        val action = createAttachmentFileChooserAction(
            project = project,
            imagesOnly = false,
            initialDirectory = initialDirectory,
            onFilesSelected = { forwarded = it },
            chooseFiles = { _, _, toSelect ->
                chosenInitialDirectory = toSelect.path
                arrayOf(selectedFile)
            },
        )
        action.actionPerformed(event())

        assertEquals(initialDirectory.path, chosenInitialDirectory)
        assertEquals(listOf(selectedFile), forwarded?.toList())
    }

    fun testGateRejectsDuplicateRequestUntilFinished() {
        val gate = AttachmentFileChooserGate()

        assertTrue(gate.tryBegin())
        assertFalse(gate.tryBegin())

        gate.finish()
        assertTrue(gate.tryBegin())
    }

    fun testCancellationFinishesRequestAndAllowsNextOne() {
        val gate = AttachmentFileChooserGate()
        val finished = AtomicInteger()
        var forwarded: Array<com.intellij.openapi.vfs.VirtualFile>? = null
        assertTrue(gate.tryBegin())
        val action = createAttachmentFileChooserAction(
            project = project,
            imagesOnly = true,
            initialDirectory = LightVirtualFile("project-root"),
            onFilesSelected = { forwarded = it },
            onFinished = {
                finished.incrementAndGet()
                gate.finish()
            },
            chooseFiles = { _, _, _ -> emptyArray() },
        )

        action.actionPerformed(event())

        assertEquals(0, forwarded?.size)
        assertEquals(1, finished.get())
        assertTrue(gate.tryBegin())
    }

    fun testDestroyedOwnerSkipsChooserAndReleasesRequest() {
        val gate = AttachmentFileChooserGate()
        val finished = AtomicInteger()
        var chooseCalled = false
        var forwarded: Array<com.intellij.openapi.vfs.VirtualFile>? = null
        assertTrue(gate.tryBegin())
        gate.dispose()
        val action = createAttachmentFileChooserAction(
            project = project,
            imagesOnly = false,
            initialDirectory = LightVirtualFile("project-root"),
            onFilesSelected = { forwarded = it },
            isOwnerActive = { gate.isActive },
            onFinished = {
                finished.incrementAndGet()
                gate.finish()
            },
            chooseFiles = { _, _, _ ->
                chooseCalled = true
                arrayOf(LightVirtualFile("selected.txt"))
            },
        )

        action.actionPerformed(event())

        assertFalse(chooseCalled)
        assertEquals(null, forwarded)
        assertEquals(1, finished.get())
        assertFalse(gate.tryBegin())
    }

    fun testProjectClosingDuringChooserDropsSelectionAndReleasesRequest() {
        val gate = AttachmentFileChooserGate()
        val finished = AtomicInteger()
        var projectActive = true
        var forwarded: Array<com.intellij.openapi.vfs.VirtualFile>? = null
        assertTrue(gate.tryBegin())
        val action = createAttachmentFileChooserAction(
            project = project,
            imagesOnly = false,
            initialDirectory = LightVirtualFile("project-root"),
            onFilesSelected = { forwarded = it },
            onFinished = {
                finished.incrementAndGet()
                gate.finish()
            },
            isProjectActive = { projectActive },
            chooseFiles = { _, _, _ ->
                projectActive = false
                arrayOf(LightVirtualFile("selected.txt"))
            },
        )

        action.actionPerformed(event())

        assertEquals(null, forwarded)
        assertEquals(1, finished.get())
        assertTrue(gate.tryBegin())
    }

    fun testChooserFailureReleasesRequest() {
        val gate = AttachmentFileChooserGate()
        val finished = AtomicInteger()
        assertTrue(gate.tryBegin())
        val action = createAttachmentFileChooserAction(
            project = project,
            imagesOnly = false,
            initialDirectory = LightVirtualFile("project-root"),
            onFilesSelected = {},
            onFinished = {
                finished.incrementAndGet()
                gate.finish()
            },
            chooseFiles = { _, _, _ -> error("chooser failed") },
        )

        assertThrows(IllegalStateException::class.java) { action.actionPerformed(event()) }
        assertEquals(1, finished.get())
        assertTrue(gate.tryBegin())
    }

    private fun event() = AnActionEvent(
        null,
        DataContext.EMPTY_CONTEXT,
        ActionPlaces.UNKNOWN,
        Presentation(),
        ActionManager.getInstance(),
        0,
    )

    private val tempDirPath: String
        get() = File(System.getProperty("java.io.tmpdir")).path
}
