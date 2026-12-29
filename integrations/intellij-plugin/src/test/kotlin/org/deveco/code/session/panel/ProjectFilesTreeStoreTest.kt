package org.deveco.code.session.panel

import com.intellij.ide.util.PropertiesComponent
import com.intellij.testFramework.LightPlatformTestCase

class ProjectFilesTreeStoreTest : LightPlatformTestCase() {
    override fun setUp() {
        super.setUp()
        PropertiesComponent.getInstance().unsetValue(ProjectFilesTreeStore.VISIBLE_KEY)
    }

    override fun tearDown() {
        PropertiesComponent.getInstance().unsetValue(ProjectFilesTreeStore.VISIBLE_KEY)
        super.tearDown()
    }

    fun testDefaultsToVisible() {
        assertTrue(ProjectFilesTreeStore.read())
    }

    fun testLatestExplicitChoiceWins() {
        ProjectFilesTreeStore.write(false)
        assertFalse(ProjectFilesTreeStore.read())

        ProjectFilesTreeStore.write(true)
        assertTrue(ProjectFilesTreeStore.read())
    }

    fun testCorruptStoredValueFallsBackToVisible() {
        PropertiesComponent.getInstance().setValue(ProjectFilesTreeStore.VISIBLE_KEY, "not-a-boolean")
        assertTrue(ProjectFilesTreeStore.read())
    }
}
