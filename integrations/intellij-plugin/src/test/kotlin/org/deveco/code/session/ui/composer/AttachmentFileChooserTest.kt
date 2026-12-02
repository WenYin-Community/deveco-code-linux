package org.deveco.code.session.ui.composer

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.testFramework.LightPlatformTestCase
import com.intellij.testFramework.LightVirtualFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import java.io.File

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
        action.actionPerformed(
            AnActionEvent(
                null,
                DataContext.EMPTY_CONTEXT,
                ActionPlaces.UNKNOWN,
                Presentation(),
                ActionManager.getInstance(),
                0,
            ),
        )

        assertEquals(initialDirectory.path, chosenInitialDirectory)
        assertEquals(listOf(selectedFile), forwarded?.toList())
    }

    private val tempDirPath: String
        get() = File(System.getProperty("java.io.tmpdir")).path
}
