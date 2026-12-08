package org.deveco.code.session.ui.composer

import com.intellij.testFramework.LightPlatformTestCase
import java.io.File

class ExternalResourceContentTest : LightPlatformTestCase() {
    fun testExternalPathDetectionUsesProjectBoundary() {
        val project = File(tempDirPath, "project")
        assertFalse(isOutsideProject(project.path, File(project, "src/Main.kt").path))
        assertTrue(isOutsideProject(project.path, File(tempDirPath, "project-other/Main.kt").path))
        assertTrue(isOutsideProject(null, File(project, "src/Main.kt").path))
    }

    fun testExternalResourceReadsSmallFileCompletely() {
        val file = File(tempDirPath, "notes.txt").apply {
            writeText("selected notes")
        }

        assertEquals("selected notes", readExternalResourceText(file.path))
    }

    fun testExternalResourceMarksTruncatedContent() {
        val file = File(tempDirPath, "large.txt").apply {
            writeText("a".repeat(MAX_EXTERNAL_RESOURCE_BYTES + 1))
        }

        val content = readExternalResourceText(file.path)

        assertTrue(content.startsWith("# File content truncated"))
        assertTrue(content.endsWith("a".repeat(MAX_EXTERNAL_RESOURCE_BYTES)))
    }

    private val tempDirPath: String
        get() = File(System.getProperty("java.io.tmpdir")).path
}
