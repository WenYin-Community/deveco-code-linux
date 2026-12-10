package org.deveco.code.search

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.LightPlatformTestCase
import java.nio.file.Files
import java.nio.file.Path

class ProjectFileSearchTest : LightPlatformTestCase() {
    private lateinit var baseVFile: com.intellij.openapi.vfs.VirtualFile

    override fun setUp() {
        super.setUp()
        baseVFile = LocalFileSystem.getInstance().findFileByPath(getProject().basePath!!)!!
    }

    fun testFindsProjectFileByName() {
        createFixtureFile("entry/src/main/ets/pages", "IndexSearchByName.ets")

        val hits = search("IndexSearchByName.ets")

        assertEquals(1, hits.size)
        assertEquals(
            "entry/src/main/ets/pages/IndexSearchByName.ets",
            hits.single().relativePath,
        )
    }

    fun testFindsProjectFileByRelativePath() {
        createFixtureFile("entry/src/main/ets/pathmatch", "IndexPathMatch.ets")

        val hits = search("pathmatch/IndexPathMatch.ets")

        assertEquals(1, hits.size)
        assertEquals(
            "entry/src/main/ets/pathmatch/IndexPathMatch.ets",
            hits.single().relativePath,
        )
    }

    fun testExcludesBuildDirectory() {
        createFixtureFile("build/project-file-search", "IgnoredBuildFile.ets")

        assertTrue(search("IgnoredBuildFile.ets").isEmpty())
    }

    private fun search(query: String): List<GlobalSearchFileHit> =
        ReadAction.compute<List<GlobalSearchFileHit>, RuntimeException> {
            searchWorkspaceFiles(getProject(), query, 20)
        }

    private fun createFixtureFile(dirPath: String, fileName: String) {
        val dir = Files.createDirectories(Path.of(getProject().basePath!!, dirPath))
        Files.createFile(dir.resolve(fileName))
        refreshIgnoringVueNoise()
    }

    private fun refreshIgnoringVueNoise() {
        repeat(3) {
            try {
                VfsUtil.markDirtyAndRefresh(false, true, false, baseVFile)
                return
            } catch (t: Throwable) {
                if (!isKnownVueTestNoise(t)) throw t
            }
        }
    }

    private fun isKnownVueTestNoise(t: Throwable): Boolean {
        var cause: Throwable? = t
        while (cause != null) {
            if (cause.stackTrace.any { it.className.startsWith("org.jetbrains.vuejs.") }) return true
            cause = cause.cause
        }
        return false
    }
}
